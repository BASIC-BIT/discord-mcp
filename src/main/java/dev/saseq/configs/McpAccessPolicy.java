package dev.saseq.configs;

import dev.saseq.DiscordSnowflake;
import dev.saseq.services.GuildOperationsService;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.entities.sticker.Sticker;
import net.dv8tion.jda.api.entities.sticker.StickerSnowflake;
import net.dv8tion.jda.api.entities.sticker.StickerUnion;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.exc.StreamConstraintsException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Optional deployment guardrails for the generic Discord tool surface.
 *
 * <p>This class filters tool exports, validates configured guild targets, and enforces explicit
 * grants for message forwarding and combined send-and-publish calls. Approval workflows and
 * operator roles belong in the MCP client. Adding or changing a tool requires an entry in
 * {@code REVIEWED_ARGUMENTS}; see the tool-surface pinning test.</p>
 */
@Component
public final class McpAccessPolicy {
    // A 50 MiB upload becomes 69,905,068 base64 characters. Do not make this policy parser the
    // limiting layer for that documented tool contract; transport and delegate limits are separate.
    static final int MAX_ARGUMENT_STRING_CHARACTERS = 70_000_000;
    static final long MAX_ARGUMENT_DOCUMENT_CHARACTERS = 70_100_000L;
    // A 256 KiB emoji becomes at most 349,528 base64 characters. Leave room for a data-URL
    // prefix and encoding variance without allowing multi-megabyte strings the delegate rejects.
    static final int MAX_EMOJI_PAYLOAD_CHARACTERS = 512_000;
    public static final int MAX_MESSAGE_PAYLOAD_CHARACTERS = 1024 * 1024;
    // About 2 MiB decoded. The transport, argument parser, and multipart builder all buffer input.
    public static final int MAX_MESSAGE_FILES_JSON_CHARACTERS = 2_800_000;
    static final int MAX_ORDINARY_ARGUMENT_STRING_CHARACTERS = 16_384;
    static final long MAX_ORDINARY_ARGUMENT_DOCUMENT_CHARACTERS = 1_000_000L;
    private static final int MAX_UNDECLARED_ARGUMENTS_REPORTED = 8;
    private static final int MAX_REPORTED_ARGUMENT_NAME_CHARACTERS = 128;
    private static final String TARGET_ACCESS_DENIED =
            "Discord target is unavailable to the bot or is outside the allowed guild scope "
                    + "(archived threads and forum posts may be absent from the channel cache)";
    private static final Set<String> COMPATIBILITY_ALIASES = Set.of(
            "find_channel", "find_category", "list_channels_in_category", "list_forum_channels",
            "get_forum_channel_info", "list_forum_tags",
            "get_channel_member_permissions", "get_channel_role_permissions",
            "get_guild_scheduled_event", "pin_message", "unpin_message");
    private static final Set<String> EXPLICIT_ONLY_WHEN_GUILD_SCOPED = Set.of(
            "create_invite", "list_invites", "create_webhook", "list_webhooks",
            "get_guild_vanity_invite", "list_guild_audit_log", "list_guild_members",
            "send_file", "download_attachment", "set_guild_scheduled_event_image",
            "pin_message",
            "unpin_message",
            "set_message_pin",
            "close_message_poll",
            "reschedule_guild_scheduled_event_occurrence",
            "create_thread",
            "create_thread_from_message",
            "join_thread",
            "leave_thread",
            "add_thread_member",
            "remove_thread_member",
            "edit_guild_onboarding",
            "edit_guild_welcome_screen",
            "create_automod_rule",
            "edit_automod_rule",
            "delete_automod_rule",
            "edit_guild_sticker",
            "delete_guild_sticker",
            "create_guild_application_command",
            "edit_guild_application_command",
            "delete_guild_application_command",
            "start_stage_instance",
            "edit_stage_instance",
            "end_stage_instance",
            "create_guild_sticker",
            "clear_message_reactions",
            "bulk_delete_messages",
            "rename_channel_webhook",
            "delete_channel_webhook",
            "edit_guild_soundboard_sound",
            "delete_guild_soundboard_sound",
            "send_soundboard_sound",
            "create_guild_soundboard_sound",
            "restore_guild_scheduled_event_occurrence",
            "publish_message");
    private static final Set<String> FILESYSTEM_TOOLS = Set.of(
            "send_file", "download_attachment", "set_guild_scheduled_event_image");
    private static final Set<String> BROADCAST_TOOLS = Set.of("publish_message");
    private static final Set<String> CREDENTIAL_TOOLS = Set.of(
            "create_invite", "list_invites", "get_guild_vanity_invite", "create_webhook", "list_webhooks");
    private static final Set<String> SCALAR_SCHEMA_TYPES = Set.of(
            "string", "number", "integer", "boolean");
    private static final Map<String, Integer> LARGE_PAYLOAD_ARGUMENT_LIMITS = Map.of(
            "create_emoji.image", MAX_EMOJI_PAYLOAD_CHARACTERS,
            "edit_guild_onboarding.onboardingJson", GuildOperationsService.MAX_ONBOARDING_CHARACTERS,
            "create_guild_soundboard_sound.audioData", GuildOperationsService.MAX_INLINE_MEDIA_ARGUMENT_CHARACTERS,
            "create_guild_sticker.fileData", GuildOperationsService.MAX_INLINE_MEDIA_ARGUMENT_CHARACTERS,
            "send_message.payloadJson", MAX_MESSAGE_PAYLOAD_CHARACTERS,
            "send_message.filesJson", MAX_MESSAGE_FILES_JSON_CHARACTERS,
            "edit_message.payloadJson", MAX_MESSAGE_PAYLOAD_CHARACTERS,
            "edit_message.filesJson", MAX_MESSAGE_FILES_JSON_CHARACTERS,
            "send_file.fileData", MAX_ARGUMENT_STRING_CHARACTERS);
    private static final Set<String> REVIEWED_CHANNEL_ID_ARGUMENTS = Set.of(
            "list_pinned_messages.channelId",
            "pin_message.channelId",
            "set_message_pin.channelId",
            "list_channels.categoryId",
            "get_channel_permissions.channelId",
            "unpin_message.channelId",
            "list_message_reaction_users.channelId",
            "get_message_poll.channelId",
            "list_poll_voters.channelId",
            "close_message_poll.channelId",
            "create_thread.channelId",
            "create_thread_from_message.channelId",
            "join_thread.threadId",
            "leave_thread.threadId",
            "list_thread_members.threadId",
            "add_thread_member.threadId",
            "remove_thread_member.threadId",
            "get_stage_instance.channelId",
            "start_stage_instance.channelId",
            "edit_stage_instance.channelId",
            "end_stage_instance.channelId",
            "clear_message_reactions.channelId",
            "bulk_delete_messages.channelId",
            "get_channel_member_permissions.channelId",
            "get_channel_role_permissions.channelId",
            "get_channel_webhook.channelId",
            "rename_channel_webhook.channelId",
            "delete_channel_webhook.channelId",
            "send_soundboard_sound.channelId",
            "add_reaction.channelId",
            "create_forum_channel.categoryId",
            "create_forum_post.channelId",
            "create_guild_scheduled_event.channelId",
            "create_invite.channelId",
            "create_stage_channel.categoryId",
            "create_text_channel.categoryId",
            "create_voice_channel.categoryId",
            "create_webhook.channelId",
            "delete_category.categoryId",
            "delete_channel.channelId",
            "delete_channel_permission_overwrite.channelId",
            "delete_message.channelId",
            "download_attachment.channelId",
            "edit_category.categoryId",
            "edit_forum_channel.categoryId", "edit_forum_channel.channelId",
            "edit_message.channelId",
            "edit_text_channel.categoryId", "edit_text_channel.channelId",
            "edit_voice_channel.channelId",
            "get_attachment.channelId",
            "get_channel_info.channelId",
            "get_forum_channel_info.channelId",
            "get_message.channelId",
            "get_thread_info.threadId",
            "list_threads.channelId",
            "search_messages.channelId",
            "get_message_replies.channelId",
            "list_channel_permission_overwrites.channelId",
            "list_channels_in_category.categoryId",
            "list_forum_posts.channelId",
            "list_forum_tags.channelId",
            "list_webhooks.channelId",
            "modify_forum_post.postId",
            "move_channel.categoryId", "move_channel.channelId",
            "move_member.channelId",
            "publish_message.channelId",
            "read_messages.channelId",
            "remove_reaction.channelId",
            "send_file.channelId",
            "send_message.channelId",
            "upsert_member_channel_permissions.channelId",
            "upsert_role_channel_permissions.channelId");
    // Pin every reviewed argument name, including aliases without an ID suffix. This makes any
    // future schema expansion fail closed instead of depending on a reviewer recognizing that a
    // new inviteCode, webhookUrl, filePath, or similar scalar carries cross-guild authority.
    private static final Map<String, Set<String>> REVIEWED_ARGUMENTS = Map.ofEntries(
            Map.entry("list_pinned_messages", Set.of("channelId", "limit", "before")),
            Map.entry("set_message_pin", Set.of("channelId", "messageId", "pinned")),
            Map.entry("get_channel_permissions", Set.of("guildId", "channelId", "userId", "roleId")),
            Map.entry("pin_message", Set.of("channelId", "messageId")),
            Map.entry("unpin_message", Set.of("channelId", "messageId")),
            Map.entry("list_message_reaction_users", Set.of("channelId", "messageId", "emoji", "limit")),
            Map.entry("get_message_poll", Set.of("channelId", "messageId")),
            Map.entry("list_poll_voters", Set.of("channelId", "messageId", "answerId", "limit")),
            Map.entry("close_message_poll", Set.of("channelId", "messageId")),
            Map.entry("create_thread", Set.of("channelId", "name", "privateThread")),
            Map.entry("create_thread_from_message", Set.of("channelId", "messageId", "name")),
            Map.entry("join_thread", Set.of("threadId")),
            Map.entry("leave_thread", Set.of("threadId")),
            Map.entry("list_thread_members", Set.of("threadId", "limit")),
            Map.entry("add_thread_member", Set.of("threadId", "userId")),
            Map.entry("remove_thread_member", Set.of("threadId", "userId")),
            Map.entry("reschedule_guild_scheduled_event_occurrence", Set.of(
                    "guildId", "eventId", "originalScheduledStartTime", "scheduledStartTime", "scheduledEndTime")),
            Map.entry("list_guild_members", Set.of("guildId", "limit", "after")),
            Map.entry("list_guild_audit_log", Set.of("guildId", "limit", "before")),
            Map.entry("get_guild_onboarding", Set.of("guildId")),
            Map.entry("edit_guild_onboarding", Set.of("guildId", "onboardingJson")),
            Map.entry("get_guild_welcome_screen", Set.of("guildId")),
            Map.entry("edit_guild_welcome_screen", Set.of("guildId", "welcomeJson")),
            Map.entry("list_automod_rules", Set.of("guildId")),
            Map.entry("get_automod_rule", Set.of("guildId", "ruleId")),
            Map.entry("create_automod_rule", Set.of("guildId", "ruleJson")),
            Map.entry("edit_automod_rule", Set.of("guildId", "ruleId", "ruleJson")),
            Map.entry("delete_automod_rule", Set.of("guildId", "ruleId")),
            Map.entry("list_guild_stickers", Set.of("guildId")),
            Map.entry("get_guild_sticker", Set.of("guildId", "stickerId")),
            Map.entry("edit_guild_sticker", Set.of("guildId", "stickerId", "name", "description", "tags")),
            Map.entry("delete_guild_sticker", Set.of("guildId", "stickerId")),
            Map.entry("list_guild_integrations", Set.of("guildId")),
            Map.entry("get_guild_vanity_invite", Set.of("guildId")),
            Map.entry("list_guild_soundboard_sounds", Set.of("guildId")),
            Map.entry("list_guild_application_commands", Set.of("guildId")),
            Map.entry("get_guild_application_command", Set.of("guildId", "commandId")),
            Map.entry("create_guild_application_command", Set.of("guildId", "commandJson")),
            Map.entry("edit_guild_application_command", Set.of("guildId", "commandId", "commandJson")),
            Map.entry("delete_guild_application_command", Set.of("guildId", "commandId")),
            Map.entry("list_global_application_commands", Set.of()),
            Map.entry("get_global_application_command", Set.of("commandId")),
            Map.entry("create_global_application_command", Set.of("commandJson")),
            Map.entry("edit_global_application_command", Set.of("commandId", "commandJson")),
            Map.entry("delete_global_application_command", Set.of("commandId")),
            Map.entry("get_stage_instance", Set.of("channelId")),
            Map.entry("start_stage_instance", Set.of("channelId", "topic")),
            Map.entry("edit_stage_instance", Set.of("channelId", "topic")),
            Map.entry("end_stage_instance", Set.of("channelId")),
            Map.entry("create_guild_sticker", Set.of("guildId", "name", "description", "tags", "fileName", "fileData")),
            Map.entry("clear_message_reactions", Set.of("channelId", "messageId", "emoji")),
            Map.entry("bulk_delete_messages", Set.of("channelId", "messageIds")),
            Map.entry("get_channel_member_permissions", Set.of("guildId", "channelId", "userId")),
            Map.entry("get_channel_role_permissions", Set.of("guildId", "channelId", "roleId")),
            Map.entry("get_channel_webhook", Set.of("channelId", "webhookId")),
            Map.entry("rename_channel_webhook", Set.of("channelId", "webhookId", "name")),
            Map.entry("delete_channel_webhook", Set.of("channelId", "webhookId")),
            Map.entry("get_guild_scheduled_event", Set.of("guildId", "eventId")),
            Map.entry("get_guild_soundboard_sound", Set.of("guildId", "soundId")),
            Map.entry("edit_guild_soundboard_sound", Set.of("guildId", "soundId", "name", "volume")),
            Map.entry("delete_guild_soundboard_sound", Set.of("guildId", "soundId")),
            Map.entry("send_soundboard_sound", Set.of("channelId", "soundId")),
            Map.entry("list_default_soundboard_sounds", Set.of("guildId")),
            Map.entry("list_guild_scheduled_event_occurrence_users", Set.of(
                    "guildId", "eventId", "originalScheduledStartTime", "limit", "after")),
            Map.entry("restore_guild_scheduled_event_occurrence", Set.of(
                    "guildId", "eventId", "originalScheduledStartTime")),
            Map.entry("create_guild_soundboard_sound", Set.of("guildId", "name", "mediaType", "audioData", "volume")),
            Map.entry("add_reaction", Set.of("channelId", "messageId", "emoji")),
            Map.entry("assign_role", Set.of("guildId", "userId", "roleId")),
            Map.entry("ban_member", Set.of(
                    "guildId", "userId", "deleteMessageSeconds", "reason")),
            Map.entry("cancel_guild_scheduled_event_occurrence", Set.of(
                    "guildId", "eventId", "originalScheduledStartTime")),
            Map.entry("create_category", Set.of("guildId", "name")),
            Map.entry("create_emoji", Set.of(
                    "guildId", "name", "image", "imageUrl", "roles")),
            Map.entry("create_forum_channel", Set.of(
                    "guildId", "name", "categoryId", "topic", "nsfw", "slowmode",
                    "position")),
            Map.entry("create_forum_post", Set.of(
                    "guildId", "channelId", "title", "message", "tagIds")),
            Map.entry("create_guild_scheduled_event", Set.of(
                    "guildId", "name", "description", "scheduledStartTime", "scheduledEndTime",
                    "entityType", "channelId", "location", "recurrenceRule")),
            Map.entry("create_invite", Set.of(
                    "guildId", "channelId", "maxAge", "maxUses", "temporary", "unique")),
            Map.entry("create_role", Set.of(
                    "guildId", "name", "color", "hoist", "mentionable", "permissions")),
            Map.entry("create_stage_channel", Set.of(
                    "guildId", "name", "categoryId", "bitrate")),
            Map.entry("create_text_channel", Set.of(
                    "guildId", "name", "categoryId", "topic", "nsfw", "slowmode",
                    "position")),
            Map.entry("create_voice_channel", Set.of(
                    "guildId", "name", "categoryId", "userLimit", "bitrate")),
            Map.entry("create_webhook", Set.of("channelId", "name")),
            Map.entry("delete_category", Set.of("guildId", "categoryId")),
            Map.entry("delete_channel", Set.of("guildId", "channelId", "reason")),
            Map.entry("delete_channel_permission_overwrite", Set.of(
                    "guildId", "channelId", "targetType", "targetId", "reason")),
            Map.entry("delete_emoji", Set.of("guildId", "emojiId")),
            Map.entry("delete_guild_scheduled_event", Set.of("guildId", "eventId")),
            Map.entry("delete_invite", Set.of("inviteCode")),
            Map.entry("delete_message", Set.of("channelId", "messageId")),
            Map.entry("delete_private_message", Set.of("userId", "messageId")),
            Map.entry("delete_role", Set.of("guildId", "roleId")),
            Map.entry("delete_webhook", Set.of("webhookId")),
            Map.entry("disconnect_member", Set.of("guildId", "userId")),
            Map.entry("download_attachment", Set.of(
                    "channelId", "messageId", "attachmentId")),
            Map.entry("edit_category", Set.of(
                    "guildId", "categoryId", "name", "position", "reason")),
            Map.entry("edit_emoji", Set.of("guildId", "emojiId", "name", "roles")),
            Map.entry("edit_forum_channel", Set.of(
                    "guildId", "channelId", "name", "topic", "nsfw", "slowmode",
                    "categoryId", "position", "defaultSort", "defaultLayout", "reason")),
            Map.entry("edit_guild_scheduled_event", Set.of(
                    "guildId", "eventId", "status", "name", "description",
                    "scheduledStartTime", "scheduledEndTime", "location", "recurrenceRule")),
            Map.entry("edit_message", Set.of("channelId", "messageId", "newMessage", "payloadJson",
                    "filesJson", "embedIndex", "embedPatchJson")),
            Map.entry("edit_private_message", Set.of("userId", "messageId", "newMessage")),
            Map.entry("edit_role", Set.of(
                    "guildId", "roleId", "name", "color", "hoist", "mentionable",
                    "permissions")),
            Map.entry("edit_text_channel", Set.of(
                    "guildId", "channelId", "name", "topic", "nsfw", "slowmode",
                    "categoryId", "position", "reason")),
            Map.entry("edit_voice_channel", Set.of(
                    "channelId", "name", "bitrate", "userLimit", "rtcRegion")),
            Map.entry("find_category", Set.of("guildId", "categoryName")),
            Map.entry("find_channel", Set.of("guildId", "channelName")),
            Map.entry("get_attachment", Set.of("channelId", "messageId", "attachmentId")),
            Map.entry("get_bans", Set.of("guildId", "limit")),
            Map.entry("get_bot_info", Set.of("guildId")),
            Map.entry("get_channel_info", Set.of("guildId", "channelId")),
            Map.entry("get_emoji_details", Set.of("guildId", "emojiId")),
            Map.entry("get_forum_channel_info", Set.of("guildId", "channelId")),
            Map.entry("get_guild_scheduled_event_users", Set.of(
                    "guildId", "eventId", "limit", "withMember")),
            Map.entry("get_invite_details", Set.of("inviteCode", "withCounts")),
            Map.entry("get_member_by_id", Set.of("userId", "guildId")),
            Map.entry("get_message", Set.of("channelId", "messageId")),
            Map.entry("get_message_replies", Set.of("channelId", "messageId", "maxMessages")),
            Map.entry("search_messages", Set.of("channelId", "searchText", "maxMessages")),
            Map.entry("list_threads", Set.of("channelId")),
            Map.entry("get_thread_info", Set.of("threadId")),
            Map.entry("get_server_info", Set.of("guildId")),
            Map.entry("get_user_id_by_name", Set.of("username", "guildId")),
            Map.entry("kick_member", Set.of("guildId", "userId", "reason")),
            Map.entry("list_active_threads", Set.of("guildId")),
            Map.entry("list_channel_permission_overwrites", Set.of("guildId", "channelId")),
            Map.entry("list_channels", Set.of("guildId", "name", "type", "categoryId")),
            Map.entry("list_channels_in_category", Set.of("guildId", "categoryId")),
            Map.entry("list_emojis", Set.of("guildId")),
            Map.entry("list_forum_channels", Set.of("guildId")),
            Map.entry("list_forum_posts", Set.of("guildId", "channelId")),
            Map.entry("list_forum_tags", Set.of("guildId", "channelId")),
            Map.entry("list_guild_scheduled_events", Set.of("guildId", "withUserCount", "eventId", "from", "to")),
            Map.entry("list_invites", Set.of("guildId")),
            Map.entry("list_roles", Set.of("guildId")),
            Map.entry("list_webhooks", Set.of("channelId")),
            Map.entry("modify_forum_post", Set.of(
                    "guildId", "postId", "locked", "archived", "pinned", "tagIds", "reason")),
            Map.entry("modify_voice_state", Set.of("guildId", "userId", "mute", "deafen")),
            Map.entry("move_channel", Set.of(
                    "guildId", "channelId", "categoryId", "position", "reason")),
            Map.entry("move_member", Set.of("guildId", "userId", "channelId")),
            Map.entry("publish_message", Set.of("channelId", "messageId")),
            Map.entry("read_messages", Set.of("channelId", "count", "before", "after", "around")),
            Map.entry("read_private_messages", Set.of(
                    "userId", "count", "before", "after", "around")),
            Map.entry("remove_reaction", Set.of("channelId", "messageId", "emoji")),
            Map.entry("remove_role", Set.of("guildId", "userId", "roleId")),
            Map.entry("remove_timeout", Set.of("guildId", "userId", "reason")),
            Map.entry("search_members", Set.of("query", "count", "guildId")),
            Map.entry("send_file", Set.of(
                    "channelId", "filePath", "fileUrl", "fileData", "fileName", "message")),
            Map.entry("send_message", Set.of("channelId", "message", "payloadJson", "filesJson", "crosspost")),
            Map.entry("send_private_message", Set.of("userId", "message")),
            Map.entry("send_webhook_message", Set.of("webhookUrl", "message")),
            Map.entry("set_guild_scheduled_event_image", Set.of(
                    "guildId", "eventId", "imageUrl", "filePath")),
            Map.entry("set_nickname", Set.of("guildId", "userId", "nick", "reason")),
            Map.entry("timeout_member", Set.of(
                    "guildId", "userId", "durationSeconds", "reason")),
            Map.entry("unban_member", Set.of("guildId", "userId", "reason")),
            Map.entry("upsert_member_channel_permissions", Set.of(
                    "guildId", "channelId", "userId", "allowRaw", "denyRaw",
                    "allowPermissions", "denyPermissions", "reason")),
            Map.entry("upsert_role_channel_permissions", Set.of(
                    "guildId", "channelId", "roleId", "allowRaw", "denyRaw",
                    "allowPermissions", "denyPermissions", "reason")));

    private final JDA jda;
    private final ObjectMapper objectMapper;
    private final ObjectMapper argumentObjectMapper;
    private final ObjectMapper ordinaryArgumentObjectMapper;
    private final ObjectMapper messagePayloadMapper;
    private final Set<String> allowedGuilds;
    private final Set<String> allowedTools;
    private final String defaultGuildId;

    public McpAccessPolicy(
            JDA jda,
            ObjectMapper objectMapper,
            @Value("${DISCORD_MCP_ALLOWED_GUILDS:}") String allowedGuilds,
            @Value("${DISCORD_MCP_ALLOWED_TOOLS:}") String allowedTools,
            @Value("${DISCORD_GUILD_ID:}") String defaultGuildId) {
        this.jda = jda;
        this.objectMapper = objectMapper;
        this.argumentObjectMapper = createArgumentObjectMapper(objectMapper);
        this.ordinaryArgumentObjectMapper = createOrdinaryArgumentObjectMapper(objectMapper);
        this.messagePayloadMapper = createArgumentObjectMapper(objectMapper,
                MAX_MESSAGE_PAYLOAD_CHARACTERS, MAX_MESSAGE_PAYLOAD_CHARACTERS);
        this.allowedGuilds = parseGuildCsv(allowedGuilds);
        this.allowedTools = parseCsv(allowedTools, "DISCORD_MCP_ALLOWED_TOOLS");
        this.defaultGuildId = validateDefaultGuild(this.allowedGuilds, defaultGuildId);
    }

    static void validateConfiguration(String allowedGuilds, String allowedTools,
                                      String defaultGuildId) {
        Set<String> parsedGuilds = parseGuildCsv(allowedGuilds);
        parseCsv(allowedTools, "DISCORD_MCP_ALLOWED_TOOLS");
        validateDefaultGuild(parsedGuilds, defaultGuildId);
    }

    static ObjectMapper createArgumentObjectMapper(ObjectMapper objectMapper) {
        return createArgumentObjectMapper(objectMapper, MAX_ARGUMENT_STRING_CHARACTERS,
                MAX_ARGUMENT_DOCUMENT_CHARACTERS);
    }

    static ObjectMapper createOrdinaryArgumentObjectMapper(ObjectMapper objectMapper) {
        return createArgumentObjectMapper(objectMapper, MAX_ORDINARY_ARGUMENT_STRING_CHARACTERS,
                MAX_ORDINARY_ARGUMENT_DOCUMENT_CHARACTERS);
    }

    private static ObjectMapper createArgumentObjectMapper(ObjectMapper objectMapper,
                                                            int maxStringLength,
                                                            long maxDocumentLength) {
        var argumentFactory = objectMapper.tokenStreamFactory().rebuild()
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .streamReadConstraints(StreamReadConstraints.builder()
                        .maxStringLength(maxStringLength)
                        .maxDocumentLength(maxDocumentLength)
                        .build())
                .build();
        return new ObjectMapper(argumentFactory);
    }

    static Set<String> reviewedToolNames() {
        return REVIEWED_ARGUMENTS.keySet();
    }

    static boolean usesLargeArgumentBudget(String toolName, Set<String> declaredArguments) {
        return !largePayloadArguments(toolName, declaredArguments).isEmpty();
    }

    private static Map<String, Integer> largePayloadArguments(String toolName,
                                                              Set<String> declaredArguments) {
        Map<String, Integer> limits = new LinkedHashMap<>();
        for (String argument : declaredArguments) {
            Integer limit = LARGE_PAYLOAD_ARGUMENT_LIMITS.get(toolName + "." + argument);
            if (limit != null) {
                limits.put(argument, limit);
            }
        }
        return Map.copyOf(limits);
    }

    /** A combined send and crosspost needs the same explicit broadcast grant as publish_message. */
    public void requirePublishAccess() {
        if (!allowedTools.contains("publish_message")) {
            throw new SecurityException("Crossposting requires publish_message in DISCORD_MCP_ALLOWED_TOOLS");
        }
    }

    public void requireForwardAccess() {
        if (!allowedTools.isEmpty() && !allowedTools.contains("get_message")) {
            throw new SecurityException("Forwarding requires get_message in DISCORD_MCP_ALLOWED_TOOLS");
        }
    }

    ToolCallbackProvider apply(ToolCallbackProvider rawProvider) {
        ToolCallback[] raw = rawProvider.getToolCallbacks();
        Set<String> available = Arrays.stream(raw)
                .map(callback -> callback.getToolDefinition().name())
                .collect(Collectors.toSet());

        Set<String> unknown = new LinkedHashSet<>(allowedTools);
        unknown.removeAll(available);
        if (!unknown.isEmpty()) {
            throw startupError("DISCORD_MCP_ALLOWED_TOOLS contains unknown tools: " + unknown);
        }

        ToolCallback[] selected = Arrays.stream(raw)
                .filter(callback -> {
                    String name = callback.getToolDefinition().name();
                    return allowedTools.isEmpty() ? !COMPATIBILITY_ALIASES.contains(name)
                            : allowedTools.contains(name);
                })
                .toArray(ToolCallback[]::new);

        if (allowedGuilds.isEmpty()) {
            reportInlineUploadAccess(Arrays.stream(selected)
                    .map(callback -> callback.getToolDefinition().name()).toList());
            return ToolCallbackProvider.from(Arrays.stream(selected)
                    .map(callback -> {
                        ToolDefinition definition = callback.getToolDefinition();
                        String name = definition.name();
                        if (!hidesCrosspost(name)) {
                            return callback;
                        }
                        ToolCallback restricted = new PolicyToolCallback(callback, schemaProperties(definition).names());
                        return restricted.getToolDefinition() == definition ? callback : restricted;
                    }).toArray(ToolCallback[]::new));
        }

        Set<String> unavailableGuilds = allowedGuilds.stream()
                .filter(guildId -> jda.getGuildById(guildId) == null)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (!unavailableGuilds.isEmpty()) {
            System.err.println("WARNING: Discord allowed guilds not currently visible to the bot: "
                    + unavailableGuilds
                    + ". The bot may be invited later, but calls targeting these guilds will fail.");
        }

        Set<String> omitted = new LinkedHashSet<>();
        ToolCallback[] scoped = Arrays.stream(selected)
                .map(callback -> scopeIfResolvable(callback, omitted))
                .filter(Objects::nonNull)
                .toArray(ToolCallback[]::new);
        if (!omitted.isEmpty()) {
            System.err.println("Discord guild scope omitted tools by default: "
                    + omitted);
        }
        Set<String> exported = Arrays.stream(scoped)
                .map(callback -> callback.getToolDefinition().name())
                .sorted()
                .collect(Collectors.toCollection(LinkedHashSet::new));
        System.err.println("Discord guild scope exported tools: " + exported);
        reportInlineUploadAccess(exported);
        return ToolCallbackProvider.from(scoped);
    }

    private static void reportInlineUploadAccess(Collection<String> exported) {
        if (!exported.contains("send_file") && (exported.contains("send_message") || exported.contains("edit_message"))) {
            System.err.println("Discord message tools include bounded inline uploads. "
                    + "Uploads from host paths or URLs require send_file.");
        }
    }

    private ToolCallback scopeIfResolvable(ToolCallback delegate, Set<String> omitted) {
        String toolName = delegate.getToolDefinition().name();
        if (EXPLICIT_ONLY_WHEN_GUILD_SCOPED.contains(toolName)
                && !allowedTools.contains(toolName)) {
            omitted.add(toolName);
            return null;
        }
        if (EXPLICIT_ONLY_WHEN_GUILD_SCOPED.contains(toolName)) {
            System.err.println("Discord guild scope is explicitly exporting " + toolName
                    + (FILESYSTEM_TOOLS.contains(toolName)
                            ? ", which can access configured host filesystem roots"
                            : BROADCAST_TOOLS.contains(toolName)
                            ? ", which broadcasts content to servers outside the allowed guild scope"
                            : CREDENTIAL_TOOLS.contains(toolName)
                            ? ", which can return a durable access credential"
                            : "list_guild_audit_log".equals(toolName)
                            ? ", which returns moderation history"
                            : "list_guild_members".equals(toolName)
                            ? ", which can page through the server member roster"
                            : ""));
        }
        SchemaProperties schema;
        try {
            schema = schemaProperties(delegate.getToolDefinition());
        } catch (IllegalArgumentException error) {
            if (allowedTools.contains(toolName)) {
                throw startupError(error.getMessage());
            }
            System.err.println("Discord guild scope omitted tool " + toolName
                    + " because its input schema is invalid or unsupported");
            return null;
        }
        Set<String> declared = schema.names();
        if (!schema.nonStringTargets().isEmpty()) {
            if (allowedTools.contains(toolName)) {
                throw startupError("Tool " + toolName
                        + " Discord target arguments must use JSON string schemas: "
                        + schema.nonStringTargets());
            }
            System.err.println("Discord guild scope omitted tool " + toolName
                    + " because its Discord target arguments are not JSON strings: "
                    + schema.nonStringTargets());
            return null;
        }
        if (!schema.structured().isEmpty()) {
            if (allowedTools.contains(toolName)) {
                throw startupError("Tool " + toolName
                        + " declares unreviewed structured arguments: " + schema.structured());
            }
            System.err.println("Discord guild scope omitted tool " + toolName
                    + " because its structured arguments need review: " + schema.structured());
            return null;
        }
        Set<String> unreviewedChannels = declared.stream()
                .filter(McpAccessPolicy::isGuildChannelArgument)
                .filter(field -> !REVIEWED_CHANNEL_ID_ARGUMENTS.contains(toolName + "." + field))
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (!unreviewedChannels.isEmpty()) {
            if (allowedTools.contains(toolName)) {
                throw startupError("Tool " + toolName
                        + " declares unreviewed Discord channel targets: "
                        + unreviewedChannels);
            }
            System.err.println("Discord guild scope omitted tool " + toolName
                    + " because its channel arguments need review: " + unreviewedChannels);
            return null;
        }
        Set<String> unreviewed = unreviewedArguments(toolName, declared);
        if (!unreviewed.isEmpty()) {
            if (allowedTools.contains(toolName)) {
                throw startupError("Tool " + toolName
                        + " declares unreviewed arguments: " + unreviewed);
            }
            System.err.println("Discord guild scope omitted tool " + toolName
                    + " because its arguments need review: " + unreviewed);
            return null;
        }
        if ("create_invite".equals(toolName)) {
            Set<String> missingBounds = Stream.of("maxAge", "maxUses")
                    .filter(bound -> !declared.contains(bound))
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            if (!missingBounds.isEmpty()) {
                throw startupError("Tool create_invite must declare policy-required arguments: "
                        + missingBounds);
            }
        }
        boolean resolvable = declared.contains("guildId")
                || declared.stream().anyMatch(McpAccessPolicy::isGuildChannelArgument);
        if (resolvable) {
            return new PolicyToolCallback(delegate, declared);
        }
        if (allowedTools.contains(toolName)) {
            throw startupError("Tool " + toolName
                    + " has no guild-resolvable target and cannot be explicitly exported under "
                    + "DISCORD_MCP_ALLOWED_GUILDS");
        }
        omitted.add(toolName);
        return null;
    }

    private final class PolicyToolCallback implements ToolCallback {
        private final ToolCallback delegate;
        private final ToolDefinition scopedDefinition;
        private final Set<String> declaredArguments;
        private final Set<String> policyArguments;
        private final ObjectMapper policyArgumentObjectMapper;
        private final Map<String, Integer> largePayloadArguments;
        private final boolean ordinaryArguments;

        private PolicyToolCallback(ToolCallback delegate, Set<String> declaredArguments) {
            this.delegate = delegate;
            ToolDefinition delegateDefinition = delegate.getToolDefinition();
            String toolName = delegateDefinition.name();
            this.declaredArguments = declaredArguments;
            Set<String> selected = declaredArguments.stream()
                    .filter(field -> "guildId".equals(field) || isGuildChannelArgument(field))
                    .collect(Collectors.toCollection(LinkedHashSet::new));
            if ("create_invite".equals(toolName)) {
                selected.add("maxAge");
                selected.add("maxUses");
            }
            if (declaredArguments.contains("payloadJson")) {
                selected.add("payloadJson");
            }
            this.policyArguments = Set.copyOf(selected);
            this.largePayloadArguments = largePayloadArguments(toolName, declaredArguments);
            this.ordinaryArguments = largePayloadArguments.isEmpty();
            this.policyArgumentObjectMapper = ordinaryArguments
                    ? ordinaryArgumentObjectMapper
                    : createArgumentObjectMapper(objectMapper,
                        largePayloadArguments.values().stream().mapToInt(Integer::intValue)
                                .max().orElseThrow(),
                        largePayloadArguments.values().stream().mapToLong(Integer::longValue)
                                .sum() + 100_000L);
            this.scopedDefinition = createPolicyDefinition(delegateDefinition,
                    defaultGuildId == null && policyArguments.contains("guildId"));
        }

        @Override
        public ToolDefinition getToolDefinition() {
            return scopedDefinition;
        }

        @Override
        public ToolMetadata getToolMetadata() {
            return delegate.getToolMetadata();
        }

        @Override
        public String call(String arguments) {
            return delegate.call(allowedGuilds.isEmpty() ? arguments : enforceGuildScope(arguments));
        }

        @Override
        public String call(String arguments, ToolContext toolContext) {
            return delegate.call(allowedGuilds.isEmpty() ? arguments : enforceGuildScope(arguments), toolContext);
        }

        private String enforceGuildScope(String arguments) {
            ParsedPolicyArguments parsedPolicy = parsePolicyArguments(
                    arguments, declaredArguments, policyArguments, policyArgumentObjectMapper,
                    ordinaryArguments, largePayloadArguments);
            Map<String, TargetArgument> parsed = parsedPolicy.arguments();
            Set<String> guildIds = resolveGuildIds(parsed, declaredArguments);
            if (guildIds.isEmpty()) {
                throw new IllegalArgumentException("A Discord guild or channel target is required");
            }
            if (!allowedGuilds.containsAll(guildIds)) {
                throw new SecurityException(TARGET_ACCESS_DENIED);
            }
            TargetArgument payload = parsed.get("payloadJson");
            if (payload != null && payload.token() != JsonToken.VALUE_NULL) {
                enforcePayloadScope(payload);
            }
            if ("create_invite".equals(delegate.getToolDefinition().name())) {
                requirePositiveInviteBound(parsed.get("maxAge"), "maxAge");
                requirePositiveInviteBound(parsed.get("maxUses"), "maxUses");
            }
            return normalizeDelegateArguments(parsedPolicy.validatedJson(), guildIds);
        }

        private String normalizeDelegateArguments(String arguments, Set<String> guildIds) {
            String normalized = normalizeAbsentArguments(arguments);
            if (!"create_invite".equals(delegate.getToolDefinition().name())) {
                return normalized;
            }
            try {
                ObjectNode root = (ObjectNode) ordinaryArgumentObjectMapper.readTree(normalized);
                JsonNode guildId = root.get("guildId");
                if ((guildId == null || guildId.isNull()
                        || (guildId.isTextual() && guildId.asText().isEmpty()))
                        && guildIds.size() == 1) {
                    root.put("guildId", guildIds.iterator().next());
                }
                for (String name : Set.of("maxAge", "maxUses")) {
                    JsonNode value = root.get(name);
                    if (value != null && value.isIntegralNumber()) {
                        root.put(name, value.asText());
                    }
                }
                return ordinaryArgumentObjectMapper.writeValueAsString(root);
            } catch (RuntimeException error) {
                throw new IllegalArgumentException("Tool arguments are not valid JSON", error);
            }
        }
    }

    private boolean hidesCrosspost(String toolName) {
        return "send_message".equals(toolName) && !allowedTools.contains("publish_message");
    }

    private ToolDefinition createPolicyDefinition(ToolDefinition delegateDefinition,
                                                  boolean requireGuildId) {
        String toolName = delegateDefinition.name();
        boolean scopedInvite = "create_invite".equals(toolName);
        boolean hideCrosspost = hidesCrosspost(toolName);
        if (!scopedInvite && !requireGuildId && !hideCrosspost) {
            return delegateDefinition;
        }
        try {
            ObjectNode schema = (ObjectNode) objectMapper.readTree(delegateDefinition.inputSchema());
            ObjectNode properties = (ObjectNode) schema.get("properties");
            boolean removeCrosspost = hideCrosspost && properties.has("crosspost");
            if (!scopedInvite && !requireGuildId && !removeCrosspost) {
                return delegateDefinition;
            }
            Set<String> requiredNames = new LinkedHashSet<>();
            JsonNode existingRequired = schema.get("required");
            if (existingRequired != null && existingRequired.isArray()) {
                existingRequired.forEach(value -> requiredNames.add(value.asText()));
            }
            if (requireGuildId) {
                requiredNames.add("guildId");
            }
            if (scopedInvite) {
                requiredNames.add("maxAge");
                requiredNames.add("maxUses");
            }
            if (removeCrosspost) {
                properties.remove("crosspost");
                requiredNames.remove("crosspost");
            }
            ArrayNode required = schema.putArray("required");
            requiredNames.forEach(required::add);

            if (scopedInvite) {
                ((ObjectNode) properties.get("maxAge")).put("description",
                        "Duration in seconds before expiry. Required as a positive integer in a "
                                + "guild-scoped deployment; 0 is rejected.");
                ((ObjectNode) properties.get("maxUses")).put("description",
                        "Maximum number of uses. Required as a positive integer in a guild-scoped "
                                + "deployment; 0 is rejected.");
            }
            return ToolDefinition.builder()
                    .name(delegateDefinition.name())
                    .description(scopedInvite ? delegateDefinition.description()
                            + " In a guild-scoped deployment, maxAge and maxUses are required "
                            + "positive integers." : delegateDefinition.description())
                    .inputSchema(objectMapper.writeValueAsString(schema))
                    .build();
        } catch (RuntimeException error) {
            throw startupError("Tool " + delegateDefinition.name()
                    + " scoped schema could not be generated");
        }
    }

    private Set<String> resolveGuildIds(Map<String, TargetArgument> arguments,
                                        Set<String> declaredArguments) {
        Set<String> guildIds = new LinkedHashSet<>();
        if (declaredArguments.contains("guildId")) {
            TargetArgument guildValue = arguments.get("guildId");
            boolean absent = guildValue == null || guildValue.token() == JsonToken.VALUE_NULL
                    || (guildValue.token() == JsonToken.VALUE_STRING
                        && guildValue.text().isEmpty());
            if (!absent) {
                guildIds.add(requireSnowflakeText(guildValue, "guildId"));
            } else if (defaultGuildId != null) {
                guildIds.add(defaultGuildId);
            }
        }

        for (String field : declaredArguments) {
            if (!isGuildChannelArgument(field)) {
                continue;
            }
            TargetArgument value = arguments.get(field);
            if (value == null || value.token() == JsonToken.VALUE_NULL) {
                continue;
            }
            // Discord edit tools use an empty optional category ID to detach a channel.
            // It contributes no guild evidence; another declared target must still establish scope.
            if (value.token() == JsonToken.VALUE_STRING && value.text().isEmpty()) {
                continue;
            }
            String channelId = requireSnowflakeText(value, field);
            GuildChannel channel = null;
            try {
                channel = jda.getGuildChannelById(channelId);
                if (channel == null) {
                    channel = jda.getThreadChannelById(channelId);
                }
            } catch (RuntimeException ignored) {
                // Invalid and uncached identifiers use the same non-disclosing denial.
            }
            if (channel == null) {
                throw new SecurityException(TARGET_ACCESS_DENIED);
            }
            guildIds.add(channel.getGuild().getId());
        }
        return guildIds;
    }

    private void enforcePayloadScope(TargetArgument payload) {
        if (payload.token() != JsonToken.VALUE_STRING) {
            throw new IllegalArgumentException("payloadJson must be a valid JSON object");
        }
        if (payload.text().isBlank()) {
            return;
        }
        Map<String, TargetArgument> targets = new LinkedHashMap<>();
        Set<String> stickerIds = new LinkedHashSet<>();
        try (JsonParser parser = messagePayloadMapper.tokenStreamFactory().createParser(payload.text())) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                throw new IllegalArgumentException("payloadJson must be a valid JSON object");
            }
            while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                String field = parser.currentName();
                JsonToken value = parser.nextToken();
                if ("message_reference".equals(field) && value != JsonToken.VALUE_NULL) {
                    readMessageReference(parser, targets);
                } else if ("sticker_ids".equals(field) && value != JsonToken.VALUE_NULL) {
                    readStickerIds(parser, stickerIds);
                } else {
                    parser.skipChildren();
                }
            }
            if (parser.currentToken() != JsonToken.END_OBJECT || parser.nextToken() != null) {
                throw new IllegalArgumentException("payloadJson must contain one JSON object");
            }
        } catch (IllegalArgumentException invalidReference) {
            throw invalidReference;
        } catch (RuntimeException error) {
            throw new IllegalArgumentException("payloadJson must be a valid JSON object with valid Discord references", error);
        }
        if (!allowedGuilds.containsAll(resolveGuildIds(targets, targets.keySet()))) {
            throw new SecurityException(TARGET_ACCESS_DENIED);
        }
        for (String id : stickerIds) {
            StickerUnion sticker;
            try {
                sticker = jda.retrieveSticker(StickerSnowflake.fromId(id)).complete();
            } catch (ErrorResponseException error) {
                throw new SecurityException(TARGET_ACCESS_DENIED);
            }
            if (sticker != null && sticker.getType() == Sticker.Type.STANDARD) {
                continue;
            }
            if (sticker == null || sticker.getType() != Sticker.Type.GUILD
                    || !allowedGuilds.contains(sticker.asGuildSticker().getGuildId())) {
                throw new SecurityException(TARGET_ACCESS_DENIED);
            }
        }
    }

    private static void readStickerIds(JsonParser parser, Set<String> stickerIds) {
        if (parser.currentToken() != JsonToken.START_ARRAY) {
            throw new IllegalArgumentException("sticker_ids must be an array");
        }
        int count = 0;
        JsonToken token;
        while ((token = parser.nextToken()) != JsonToken.END_ARRAY) {
            if (++count > 3 || (token != JsonToken.VALUE_STRING && token != JsonToken.VALUE_NUMBER_INT)) {
                throw new IllegalArgumentException("sticker_ids must contain at most three Discord snowflakes");
            }
            stickerIds.add(DiscordSnowflake.canonicalize(parser.getText()));
        }
    }

    private static void readMessageReference(JsonParser parser, Map<String, TargetArgument> targets) {
        if (parser.currentToken() != JsonToken.START_OBJECT) {
            throw new IllegalArgumentException("message_reference must be an object");
        }
        while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
            String argument = switch (parser.currentName()) {
                case "channel_id" -> "channelId";
                case "guild_id" -> "guildId";
                default -> null;
            };
            JsonToken token = parser.nextToken();
            if (argument != null && token != JsonToken.VALUE_NULL) {
                if (token != JsonToken.VALUE_STRING && token != JsonToken.VALUE_NUMBER_INT) {
                    throw new IllegalArgumentException("message_reference IDs must be Discord snowflakes");
                }
                // Discord payload IDs may be strings or integers. The scope resolver expects strings.
                targets.put(argument, new TargetArgument(JsonToken.VALUE_STRING, parser.getText()));
            }
            parser.skipChildren();
        }
        if (parser.currentToken() != JsonToken.END_OBJECT) {
            throw new IllegalArgumentException("message_reference must be an object");
        }
    }

    private ParsedPolicyArguments parsePolicyArguments(
            String arguments, Set<String> declaredArguments, Set<String> policyArguments,
            ObjectMapper parserObjectMapper, boolean ordinaryArguments,
            Map<String, Integer> largePayloadArguments) {
        if (arguments == null || arguments.isBlank() || "null".equals(arguments.strip())) {
            return new ParsedPolicyArguments(Map.of(), "{}");
        }
        try {
            // Upload-capable tools keep the streaming path so their documented payloads are not
            // copied into a tree. Ordinary tools have no large-string contract, so force a
            // bounded validation pass before decoding any target value.
            String validatedJson = arguments;
            if (ordinaryArguments) {
                JsonNode validated = parserObjectMapper.readTree(arguments);
                if (validated == null || !validated.isObject()) {
                    throw new IllegalArgumentException("Tool arguments must be a JSON object");
                }
                validatedJson = parserObjectMapper.writeValueAsString(validated);
            }
            Map<String, TargetArgument> parsed = new LinkedHashMap<>();
            Set<String> undeclared = new LinkedHashSet<>();
            int undeclaredCount = 0;
            try (JsonParser parser = parserObjectMapper.tokenStreamFactory()
                    .createParser(arguments)) {
                if (parser.nextToken() != JsonToken.START_OBJECT) {
                    throw new IllegalArgumentException("Tool arguments must be a JSON object");
                }
                while (parser.nextToken() != JsonToken.END_OBJECT) {
                    if (parser.currentToken() != JsonToken.PROPERTY_NAME) {
                        throw new IllegalArgumentException("Tool arguments are not valid JSON");
                    }
                    if (parser.getTextLength() > MAX_ORDINARY_ARGUMENT_STRING_CHARACTERS) {
                        throw new IllegalArgumentException(
                                "Tool argument name exceeds the maximum supported size");
                    }
                    String field = parser.currentName();
                    JsonToken valueToken = parser.nextToken();
                    if (valueToken == null) {
                        throw new IllegalArgumentException("Tool arguments are not valid JSON");
                    }
                    if (!declaredArguments.contains(field)) {
                        undeclaredCount++;
                        if (undeclared.size() < MAX_UNDECLARED_ARGUMENTS_REPORTED) {
                            undeclared.add(abbreviateArgumentName(field));
                        }
                    } else if (valueToken == JsonToken.START_OBJECT
                            || valueToken == JsonToken.START_ARRAY) {
                        // Startup review admits only scalar-typed declared arguments, so a
                        // structured value here is malformed and must not be streamed through.
                        throw new IllegalArgumentException(field
                                + " must be a JSON scalar value");
                    }
                    consumeArgumentValue(parser, field, largePayloadArguments.get(field));
                    if (policyArguments.contains(field)) {
                        // Jackson must decode a string token to report its length. The global read
                        // constraint still bounds that allocation before this target-specific cap.
                        if (("guildId".equals(field) || isGuildChannelArgument(field))
                                && valueToken == JsonToken.VALUE_STRING
                                && parser.getTextLength() > 20) {
                            throw new IllegalArgumentException(field
                                    + " must be at most 20 characters");
                        }
                        String text = valueToken == JsonToken.VALUE_STRING
                                || valueToken == JsonToken.VALUE_NUMBER_INT
                                ? parser.getText() : null;
                        parsed.put(field, new TargetArgument(valueToken, text));
                    }
                }
                if (parser.nextToken() != null) {
                    throw new IllegalArgumentException("Tool arguments must contain one JSON object");
                }
            }
            if (!undeclared.isEmpty()) {
                String remainder = undeclaredCount > undeclared.size()
                        ? " (and " + (undeclaredCount - undeclared.size()) + " more)" : "";
                throw new IllegalArgumentException(
                        "Tool arguments contain undeclared properties: " + undeclared + remainder);
            }
            return new ParsedPolicyArguments(Map.copyOf(parsed), validatedJson);
        } catch (IllegalArgumentException error) {
            throw error;
        } catch (StreamConstraintsException error) {
            throw new IllegalArgumentException(
                    "Tool arguments exceed the maximum supported size", error);
        } catch (RuntimeException error) {
            throw new IllegalArgumentException("Tool arguments are not valid JSON", error);
        }
    }

    private static String abbreviateArgumentName(String field) {
        if (field.length() <= MAX_REPORTED_ARGUMENT_NAME_CHARACTERS) {
            return field;
        }
        return field.substring(0, MAX_REPORTED_ARGUMENT_NAME_CHARACTERS) + "...";
    }

    private static void consumeArgumentValue(JsonParser parser, String field,
                                             Integer payloadStringLimit) {
        JsonToken token = parser.currentToken();
        int depth = token == JsonToken.START_OBJECT || token == JsonToken.START_ARRAY ? 1 : 0;
        while (true) {
            int stringLimit = payloadStringLimit != null
                    ? payloadStringLimit : MAX_ORDINARY_ARGUMENT_STRING_CHARACTERS;
            if ((token == JsonToken.VALUE_STRING && parser.getTextLength() > stringLimit)
                    || (token == JsonToken.PROPERTY_NAME
                        && parser.getTextLength() > MAX_ORDINARY_ARGUMENT_STRING_CHARACTERS)) {
                throw new IllegalArgumentException(abbreviateArgumentName(field)
                        + " exceeds the maximum supported size");
            }
            if (depth == 0) {
                return;
            }
            token = parser.nextToken();
            if (token == null) {
                throw new IllegalArgumentException("Tool arguments are not valid JSON");
            }
            if (token == JsonToken.START_OBJECT || token == JsonToken.START_ARRAY) {
                depth++;
            } else if (token == JsonToken.END_OBJECT || token == JsonToken.END_ARRAY) {
                depth--;
            }
        }
    }

    private record TargetArgument(JsonToken token, String text) {
    }

    private record ParsedPolicyArguments(Map<String, TargetArgument> arguments,
                                         String validatedJson) {
    }

    private static void requirePositiveInviteBound(TargetArgument value, String name) {
        if (value == null || (value.token() != JsonToken.VALUE_STRING
                && value.token() != JsonToken.VALUE_NUMBER_INT)
                || value.text() == null || value.text().isEmpty()) {
            throw new IllegalArgumentException(name
                    + " must be explicitly set to a positive integer for a guild-scoped invite");
        }
        try {
            if (Integer.parseInt(value.text()) <= 0) {
                throw new IllegalArgumentException(name
                        + " must be a positive integer for a guild-scoped invite");
            }
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException(name
                    + " must be a positive integer for a guild-scoped invite", error);
        }
    }

    private record SchemaProperties(Set<String> names, Set<String> structured,
                                    Set<String> nonStringTargets) {
    }

    private SchemaProperties schemaProperties(ToolDefinition definition) {
        try {
            JsonNode schema = objectMapper.readTree(definition.inputSchema());
            JsonNode properties = schema == null ? null : schema.get("properties");
            if (properties == null || properties.isNull()) {
                return new SchemaProperties(Set.of(), Set.of(), Set.of());
            }
            if (!properties.isObject()) {
                throw new IllegalArgumentException("Tool " + definition.name()
                        + " has no object properties in its input schema");
            }
            Set<String> names = new LinkedHashSet<>();
            Set<String> structured = new LinkedHashSet<>();
            Set<String> nonStringTargets = new LinkedHashSet<>();
            properties.propertyNames().forEach(name -> {
                names.add(name);
                JsonNode property = properties.get(name);
                JsonNode type = property == null ? null : property.get("type");
                if (type == null || !type.isTextual()
                        || !SCALAR_SCHEMA_TYPES.contains(type.asText())) {
                    structured.add(name);
                } else if (("guildId".equals(name) || isGuildChannelArgument(name))
                        && !"string".equals(type.asText())) {
                    nonStringTargets.add(name);
                }
            });
            return new SchemaProperties(Set.copyOf(names), Set.copyOf(structured),
                    Set.copyOf(nonStringTargets));
        } catch (RuntimeException error) {
            if (error instanceof IllegalArgumentException) {
                throw error;
            }
            throw new IllegalArgumentException(
                    "Tool " + definition.name() + " has an invalid input schema", error);
        }
    }

    static boolean isGuildChannelArgument(String field) {
        String normalized = field.toLowerCase(Locale.ROOT);
        return normalized.endsWith("id") && (normalized.contains("channel")
                || normalized.contains("category") || normalized.contains("forum")
                || normalized.contains("thread") || normalized.contains("post"));
    }

    private static Set<String> unreviewedArguments(String toolName, Set<String> declared) {
        Set<String> reviewed = REVIEWED_ARGUMENTS.getOrDefault(toolName, Set.of());
        return declared.stream()
                .filter(field -> !reviewed.contains(field))
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private static String requireSnowflakeText(TargetArgument value, String name) {
        if (value.token() != JsonToken.VALUE_STRING || !DiscordSnowflake.isValid(value.text())) {
            throw new IllegalArgumentException(name
                    + " must be a 17-20 digit Discord snowflake encoded as a JSON string");
        }
        return DiscordSnowflake.canonicalize(value.text());
    }

    static Set<String> parseGuildCsv(String raw) {
        return parseCsv(raw, "DISCORD_MCP_ALLOWED_GUILDS").stream()
                .map(value -> {
                    requireSnowflake(value, "DISCORD_MCP_ALLOWED_GUILDS entries");
                    return DiscordSnowflake.canonicalize(value);
                })
                .collect(Collectors.toUnmodifiableSet());
    }

    private static Set<String> parseCsv(String raw, String name) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }
        Set<String> values = Arrays.stream(raw.split(",", -1))
                .map(String::trim)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (values.contains("")) {
            throw startupError(name + " contains an empty entry");
        }
        return Set.copyOf(values);
    }

    private static String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static void requireSnowflake(String value, String name) {
        if (!DiscordSnowflake.isValid(value)) {
            throw startupError(name + " must be 17-20 digit Discord snowflakes");
        }
    }

    private static String validateDefaultGuild(Set<String> allowedGuilds, String defaultGuildId) {
        String normalizedDefaultGuildId = trimToNull(defaultGuildId);
        if (allowedGuilds.isEmpty()) {
            return normalizedDefaultGuildId;
        }
        if (defaultGuildId != null && !defaultGuildId.isEmpty()
                && !defaultGuildId.strip().equals(defaultGuildId)) {
            throw startupError("DISCORD_GUILD_ID must not contain surrounding whitespace");
        }
        if (normalizedDefaultGuildId != null) {
            requireSnowflake(normalizedDefaultGuildId, "DISCORD_GUILD_ID");
            String canonicalDefaultGuildId = DiscordSnowflake.canonicalize(
                    normalizedDefaultGuildId);
            if (!allowedGuilds.contains(canonicalDefaultGuildId)) {
                throw startupError("DISCORD_GUILD_ID must be in DISCORD_MCP_ALLOWED_GUILDS");
            }
            return canonicalDefaultGuildId;
        }
        return null;
    }

    private static String normalizeAbsentArguments(String arguments) {
        return arguments == null || arguments.isBlank() || "null".equals(arguments.strip())
                ? "{}" : arguments;
    }

    private static PolicyStartupException startupError(String message) {
        System.err.println("ERROR: " + message);
        return new PolicyStartupException(message);
    }

    static final class PolicyStartupException extends IllegalArgumentException {
        private PolicyStartupException(String message) {
            super(message);
        }
    }
}
