package dev.saseq.services;

import dev.saseq.DiscordSnowflake;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.requests.Method;
import net.dv8tion.jda.api.requests.Route;
import net.dv8tion.jda.api.utils.data.DataArray;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.api.utils.data.DataType;
import net.dv8tion.jda.api.utils.FileUpload;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Base64;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.IntStream;

@Service
public class GuildOperationsService {
    public static final int MAX_ONBOARDING_CHARACTERS = 1_000_000;
    private static final String ONBOARDING = "guilds/{guild_id}/onboarding";
    private static final Map<String, DataType> ONBOARDING_FIELDS = Map.of(
            "prompts", DataType.ARRAY, "default_channel_ids", DataType.ARRAY,
            "enabled", DataType.BOOLEAN, "mode", DataType.INT);
    private static final Set<String> ONBOARDING_PROMPT_FIELDS = Set.of(
            "id", "title", "single_select", "required", "in_onboarding", "type");
    private static final Set<String> ONBOARDING_OPTION_FIELDS = Set.of(
            "id", "title", "description", "role_ids", "channel_ids", "emoji_id", "emoji_name", "emoji_animated");
    private static final String AUTOMOD = "guilds/{guild_id}/auto-moderation/rules";
    private static final String AUTOMOD_RULE = AUTOMOD + "/{rule_id}";
    private static final String STICKERS = "guilds/{guild_id}/stickers";
    private static final String STICKER = STICKERS + "/{sticker_id}";
    private static final Map<String, Set<String>> STICKER_MEDIA_TYPES = Map.of(
            "png", Set.of("image/png"), "apng", Set.of("image/png", "image/apng"),
            "gif", Set.of("image/gif"), "json", Set.of("application/json", "application/lottie+json"));
    private static final int MAX_INLINE_MEDIA_BYTES = 512 * 1024;
    private static final int MAX_INLINE_MEDIA_BASE64_CHARACTERS = 4 * ((MAX_INLINE_MEDIA_BYTES + 2) / 3);
    public static final int MAX_INLINE_MEDIA_ARGUMENT_CHARACTERS = MAX_INLINE_MEDIA_BASE64_CHARACTERS + 64;
    private static final String SOUND = "guilds/{guild_id}/soundboard-sounds/{sound_id}";
    private static final Set<String> AUDIT_CREDENTIAL_KEYS = Set.of("code", "vanity_url_code");
    private final Object[] onboardingLocks = IntStream.range(0, 32).mapToObj(i -> new Object()).toArray();
    private final JDA jda;
    private final String defaultGuildId;

    public GuildOperationsService(JDA jda, @Value("${DISCORD_GUILD_ID:}") String defaultGuildId) {
        this.jda = jda;
        this.defaultGuildId = defaultGuildId;
    }

    @Tool(name = "list_guild_members", description = "List a page of server members with stable user and role IDs")
    public String listGuildMembers(
            @ToolParam(description = "Discord server ID", required = false) String guildId,
            @ToolParam(description = "Maximum results, 1 to 100 (default 25)", required = false) Integer limit,
            @ToolParam(description = "Return members after this user ID", required = false) String after) {
        return DiscordRest.request(jda, page(DiscordRest.route(Method.GET, "guilds/{guild_id}/members",
                getGuildId(guildId)), limit, "after", after), null);
    }

    @Tool(name = "list_guild_audit_log", description = "List recent server audit log entries, with invite codes and webhook credentials removed")
    public String listGuildAuditLog(
            @ToolParam(description = "Discord server ID", required = false) String guildId,
            @ToolParam(description = "Maximum results, 1 to 100 (default 25)", required = false) Integer limit,
            @ToolParam(description = "Return entries before this snowflake ID", required = false) String before) {
        Route.CompiledRoute route = page(DiscordRest.route(Method.GET, "guilds/{guild_id}/audit-logs",
                getGuildId(guildId)), limit, "before", before);
        DataObject log = DiscordRest.readCompleteObject(jda, route, 1_000_000);
        forEachObject(log, "audit_log_entries", entry -> forEachObject(entry, "changes", change -> {
            if (AUDIT_CREDENTIAL_KEYS.contains(change.getString("key", ""))) {
                change.remove("old_value");
                change.remove("new_value");
                change.put("redacted", true);
            }
        }));
        forEachObject(log, "webhooks", webhook -> {
            webhook.remove("token");
            webhook.remove("url");
        });
        return DiscordRest.boundedResponse(route, log.toString());
    }

    @Tool(name = "get_guild_onboarding", description = "Read the server's onboarding prompts and default channel IDs")
    public String getGuildOnboarding(
            @ToolParam(description = "Discord server ID", required = false) String guildId) {
        return request(Method.GET, ONBOARDING, null, getGuildId(guildId));
    }

    @Tool(name = "edit_guild_onboarding", description = "Update selected server onboarding fields. Supplied prompts or default channels replace that list.")
    public String editGuildOnboarding(
            @ToolParam(description = "Discord server ID", required = false) String guildId,
            @ToolParam(description = "Onboarding JSON fields to change: prompts, default_channel_ids, enabled, or mode") String onboardingJson) {
        String target = getGuildId(guildId);
        DataObject patch = fields("onboardingJson", onboardingJson, ONBOARDING_FIELDS.keySet(), MAX_ONBOARDING_CHARACTERS);
        validateOnboarding(target, patch);
        // Serialize read-modify-write operations without locking every guild on one monitor.
        synchronized (onboardingLocks[Math.floorMod(target.hashCode(), onboardingLocks.length)]) {
            return updateOnboarding(target, patch);
        }
    }

    private String updateOnboarding(String target, DataObject patch) {
        DataObject current = DiscordRest.readCompleteObject(jda,
                DiscordRest.route(Method.GET, ONBOARDING, target), MAX_ONBOARDING_CHARACTERS);
        DataObject replacement = DataObject.empty();
        for (var field : ONBOARDING_FIELDS.entrySet()) {
            String name = field.getKey();
            DataObject source = patch.hasKey(name) ? patch : current;
            if (!source.hasKey(name) || !source.isType(name, field.getValue())) {
                throw new IllegalStateException("Discord onboarding is missing " + name
                        + " or returned an invalid value; no update was sent");
            }
            replacement.put(name, "prompts".equals(name) ? onboardingRequestPrompts(source) : source.get(name));
        }
        if (replacement.toString().length() > MAX_ONBOARDING_CHARACTERS) {
            throw new IllegalArgumentException("The combined onboarding configuration exceeds the supported size");
        }
        return request(Method.PUT, ONBOARDING, replacement, target);
    }

    @Tool(name = "get_guild_welcome_screen", description = "Read the server's welcome screen")
    public String getGuildWelcomeScreen(
            @ToolParam(description = "Discord server ID", required = false) String guildId) {
        return request(Method.GET, "guilds/{guild_id}/welcome-screen", null, getGuildId(guildId));
    }

    @Tool(name = "edit_guild_welcome_screen", description = "Update the welcome description, welcome channels, or enabled state")
    public String editGuildWelcomeScreen(
            @ToolParam(description = "Discord server ID", required = false) String guildId,
            @ToolParam(description = "Discord welcome JSON with enabled, description, or welcome_channels") String welcomeJson) {
        String target = getGuildId(guildId);
        DataObject body = fields("welcomeJson", welcomeJson, Set.of("enabled", "description", "welcome_channels"), 16_384);
        forEachObject(body, "welcome_channels", entry -> {
            if (!entry.isType("channel_id", DataType.STRING)) {
                throw new IllegalArgumentException("Each welcome_channels entry requires a channel_id string");
            }
            requireChannel(target, entry.getString("channel_id"));
        });
        return request(Method.PATCH, "guilds/{guild_id}/welcome-screen", body, target);
    }

    @Tool(name = "list_automod_rules", description = "List a server's AutoMod rules")
    public String listAutomodRules(
            @ToolParam(description = "Discord server ID", required = false) String guildId) {
        return request(Method.GET, AUTOMOD, null, getGuildId(guildId));
    }

    @Tool(name = "get_automod_rule", description = "Read one server AutoMod rule")
    public String getAutomodRule(
            @ToolParam(description = "Discord server ID", required = false) String guildId,
            @ToolParam(description = "AutoMod rule ID") String ruleId) {
        return request(Method.GET, AUTOMOD_RULE, null, getGuildId(guildId), ruleId);
    }

    @Tool(name = "create_automod_rule", description = "Create a server AutoMod rule")
    public String createAutomodRule(
            @ToolParam(description = "Discord server ID", required = false) String guildId,
            @ToolParam(description = "AutoMod JSON with name, event_type, trigger_metadata, actions, enabled, exempt_roles, exempt_channels. Include trigger_type for create.") String ruleJson) {
        String target = getGuildId(guildId);
        return request(Method.POST, AUTOMOD, autoModBody(target, ruleJson, true), target);
    }

    @Tool(name = "edit_automod_rule", description = "Edit a server AutoMod rule")
    public String editAutomodRule(
            @ToolParam(description = "Discord server ID", required = false) String guildId,
            @ToolParam(description = "AutoMod rule ID") String ruleId,
            @ToolParam(description = "AutoMod JSON with name, event_type, trigger_metadata, actions, enabled, exempt_roles, exempt_channels. Include trigger_type for create.") String ruleJson) {
        String target = getGuildId(guildId);
        return request(Method.PATCH, AUTOMOD_RULE, autoModBody(target, ruleJson, false), target, ruleId);
    }

    @Tool(name = "delete_automod_rule", description = "Delete a server AutoMod rule")
    public String deleteAutomodRule(
            @ToolParam(description = "Discord server ID", required = false) String guildId,
            @ToolParam(description = "AutoMod rule ID") String ruleId) {
        request(Method.DELETE, AUTOMOD_RULE, null, getGuildId(guildId), ruleId);
        return "Deleted AutoMod rule " + ruleId;
    }

    @Tool(name = "list_guild_stickers", description = "List a server's stickers")
    public String listGuildStickers(
            @ToolParam(description = "Discord server ID", required = false) String guildId) {
        return request(Method.GET, STICKERS, null, getGuildId(guildId));
    }

    @Tool(name = "get_guild_sticker", description = "Read a server sticker's details")
    public String getGuildSticker(
            @ToolParam(description = "Discord server ID", required = false) String guildId,
            @ToolParam(description = "Server sticker ID") String stickerId) {
        return request(Method.GET, STICKER, null, getGuildId(guildId), stickerId);
    }

    @Tool(name = "edit_guild_sticker", description = "Edit a server sticker's name, description, or tags")
    public String editGuildSticker(
            @ToolParam(description = "Discord server ID", required = false) String guildId,
            @ToolParam(description = "Server sticker ID") String stickerId,
            @ToolParam(description = "New name", required = false) String name,
            @ToolParam(description = "New description", required = false) String description,
            @ToolParam(description = "New tags (comma-separated)", required = false) String tags) {
        DataObject body = DataObject.empty();
        if (name != null && !name.isBlank()) body.put("name", name);
        if (description != null) body.put("description", description);
        if (tags != null) body.put("tags", tags);
        if (body.keys().isEmpty()) {
            throw new IllegalArgumentException("Supply at least one sticker field to edit");
        }
        return request(Method.PATCH, STICKER, body, getGuildId(guildId), stickerId);
    }

    @Tool(name = "delete_guild_sticker", description = "Delete a server sticker")
    public String deleteGuildSticker(
            @ToolParam(description = "Discord server ID", required = false) String guildId,
            @ToolParam(description = "Server sticker ID") String stickerId) {
        request(Method.DELETE, STICKER, null, getGuildId(guildId), stickerId);
        return "Deleted server sticker " + stickerId;
    }

    @Tool(name = "list_guild_integrations", description = "List the integrations installed in a server")
    public String listGuildIntegrations(
            @ToolParam(description = "Discord server ID", required = false) String guildId) {
        return request(Method.GET, "guilds/{guild_id}/integrations", null, getGuildId(guildId));
    }

    @Tool(name = "get_guild_vanity_invite", description = "Read the server's vanity invite and use count")
    public String getGuildVanityInvite(
            @ToolParam(description = "Discord server ID", required = false) String guildId) {
        return request(Method.GET, "guilds/{guild_id}/vanity-url", null, getGuildId(guildId));
    }

    @Tool(name = "list_guild_soundboard_sounds", description = "List a server's available soundboard sounds")
    public String listGuildSoundboardSounds(
            @ToolParam(description = "Discord server ID", required = false) String guildId) {
        return request(Method.GET, "guilds/{guild_id}/soundboard-sounds", null, getGuildId(guildId));
    }

    @Tool(name = "create_guild_sticker", description = "Upload an inline PNG, APNG, GIF, or Lottie sticker to a server")
    public String createGuildSticker(
            @ToolParam(description = "Discord server ID", required = false) String guildId,
            @ToolParam(description = "Sticker name") String name,
            @ToolParam(description = "Sticker description, or an empty string") String description,
            @ToolParam(description = "Related emoji or comma-separated tags") String tags,
            @ToolParam(description = "Filename with a .png, .apng, .gif, or .json extension") String fileName,
            @ToolParam(description = "Base64 file bytes or base64 data URI, at most 512 KiB decoded") String fileData) {
        String target = getGuildId(guildId);
        if (fileName == null || !fileName.matches("[A-Za-z0-9_\\-]{1,96}\\.(png|apng|gif|json)")) {
            throw new IllegalArgumentException("Use a plain sticker filename with a supported extension");
        }
        String extension = fileName.substring(fileName.lastIndexOf('.') + 1);
        byte[] bytes = decodeMedia(fileData, "fileData", STICKER_MEDIA_TYPES.get(extension), "fileName extension");
        var guild = jda.getGuildById(target);
        if (guild == null) {
            throw new IllegalArgumentException("Discord server not found");
        }
        var file = FileUpload.fromData(bytes, fileName);
        return "Created sticker " + guild.createSticker(name, description, file, tags).complete().getId();
    }

    @Tool(name = "create_guild_soundboard_sound", description = "Upload a short MP3 or Ogg sound to a server soundboard")
    public String createGuildSoundboardSound(
            @ToolParam(description = "Discord server ID", required = false) String guildId,
            @ToolParam(description = "Sound name") String name,
            @ToolParam(description = "Audio media type: audio/mpeg or audio/ogg") String mediaType,
            @ToolParam(description = "Base64 audio or base64 data URI, up to 512 KiB decoded") String audioData,
            @ToolParam(description = "Volume from 0 to 1 (default 1)", required = false) Double volume) {
        if (!"audio/mpeg".equals(mediaType) && !"audio/ogg".equals(mediaType)) {
            throw new IllegalArgumentException("mediaType must be audio/mpeg or audio/ogg");
        }
        byte[] bytes = decodeMedia(audioData, "audioData", Set.of(mediaType), "mediaType");
        DataObject body = DataObject.empty().put("name", name)
                .put("sound", "data:" + mediaType + ";base64," + Base64.getEncoder().encodeToString(bytes));
        if (volume != null) body.put("volume", soundVolume(volume));
        return request(Method.POST, "guilds/{guild_id}/soundboard-sounds", body, getGuildId(guildId));
    }

    private static double soundVolume(double volume) {
        if (!Double.isFinite(volume) || volume < 0 || volume > 1) {
            throw new IllegalArgumentException("volume must be between 0 and 1");
        }
        return volume;
    }

    private static byte[] decodeMedia(String argument, String field, Set<String> allowedTypes, String typeField) {
        String limitMessage = field + " must contain nonempty base64 data of at most 512 KiB decoded";
        if (argument == null || argument.length() > MAX_INLINE_MEDIA_ARGUMENT_CHARACTERS) {
            throw new IllegalArgumentException(limitMessage);
        }
        String data = argument.strip();
        if (data.startsWith("data:")) {
            int comma = data.indexOf(',');
            if (comma < 0 || !data.substring(0, comma).matches("data:[A-Za-z0-9.+-]+/[A-Za-z0-9.+-]+;base64")) {
                throw new IllegalArgumentException(field + " must be raw base64 or a base64 data URI");
            }
            String mediaType = data.substring("data:".length(), data.indexOf(';'));
            if (!allowedTypes.contains(mediaType)) {
                throw new IllegalArgumentException(field + " data URI media type must match " + typeField
                        + " (" + allowedTypes + ")");
            }
            data = data.substring(comma + 1);
        }
        if (data.isEmpty() || data.length() > MAX_INLINE_MEDIA_BASE64_CHARACTERS) {
            throw new IllegalArgumentException(limitMessage);
        }
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(data);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException(field + " must be raw base64 or a base64 data URI", error);
        }
        if (bytes.length > MAX_INLINE_MEDIA_BYTES) {
            throw new IllegalArgumentException(limitMessage);
        }
        return bytes;
    }

    private String getGuildId(String guildId) {
        return DiscordRest.resolveGuildId(guildId, defaultGuildId);
    }

    private String request(Method method, String path, DataObject body, String... ids) {
        return DiscordRest.request(jda, DiscordRest.route(method, path, ids), body);
    }

    private static Route.CompiledRoute page(Route.CompiledRoute route, Integer limit,
                                             String cursorName, String cursor) {
        String size = Integer.toString(DiscordRest.pageSize(limit));
        return cursor == null || cursor.isBlank() ? route.withQueryParams("limit", size)
                : route.withQueryParams("limit", size, cursorName, DiscordSnowflake.canonicalize(cursor));
    }

    private void requireChannel(String guildId, String channelId) {
        String id = DiscordSnowflake.canonicalize(channelId);
        GuildChannel channel = jda.getGuildChannelById(id);
        if (channel == null) {
            channel = jda.getThreadChannelById(id);
        }
        if (channel == null || !guildId.equals(channel.getGuild().getId())) {
            throw new IllegalArgumentException("Channel is unavailable or belongs to another server: " + channelId);
        }
    }

    private DataObject autoModBody(String guildId, String json, boolean create) {
        Set<String> allowed = new HashSet<>(Set.of("name", "event_type", "trigger_metadata", "actions",
                "enabled", "exempt_roles", "exempt_channels"));
        if (create) allowed.add("trigger_type");
        DataObject body = fields("ruleJson", json, allowed, 16_384);
        validateChannels(guildId, body, "exempt_channels");
        validateRoles(guildId, body, "exempt_roles");
        forEachObject(body, "actions", action -> {
            if (action.hasKey("metadata") && !action.isNull("metadata")) {
                if (!action.isType("metadata", DataType.OBJECT)) {
                    throw new IllegalArgumentException("AutoMod action metadata must be an object");
                }
                String alertChannel = action.getObject("metadata").getString("channel_id", null);
                if (alertChannel != null) requireChannel(guildId, alertChannel);
            }
        });
        return body;
    }

    private void validateOnboarding(String guildId, DataObject body) {
        ONBOARDING_FIELDS.forEach((field, type) -> requireOnboardingType(body, field, type));
        validateChannels(guildId, body, "default_channel_ids");
        forEachObject(body, "prompts", prompt -> forEachObject(prompt, "options", option -> {
            validateChannels(guildId, option, "channel_ids");
            validateRoles(guildId, option, "role_ids");
        }));
    }

    private static DataArray onboardingRequestPrompts(DataObject source) {
        DataArray prompts = DataArray.empty();
        forEachObject(source, "prompts", prompt -> {
            if (!prompt.isType("options", DataType.ARRAY)) {
                throw new IllegalArgumentException("Each onboarding prompt requires an options array");
            }
            DataArray options = DataArray.empty();
            forEachObject(prompt, "options", option -> {
                DataObject request = copyOnboardingFields(option, ONBOARDING_OPTION_FIELDS, "emoji", "option");
                // Discord reads an emoji object but accepts separate emoji fields in a replacement.
                if (option.hasKey("emoji") && !option.isNull("emoji")) {
                    if (!option.isType("emoji", DataType.OBJECT)) {
                        throw new IllegalArgumentException("Onboarding option emoji must be an object");
                    }
                    DataObject emoji = option.getObject("emoji");
                    copyEmojiProperty(request, emoji, "id", "emoji_id");
                    copyEmojiProperty(request, emoji, "name", "emoji_name");
                    copyEmojiProperty(request, emoji, "animated", "emoji_animated");
                }
                options.add(request);
            });
            prompts.add(copyOnboardingFields(prompt, ONBOARDING_PROMPT_FIELDS, "options", "prompt")
                    .put("options", options));
        });
        return prompts;
    }

    private static DataObject copyOnboardingFields(DataObject source, Set<String> fields,
                                                  String transformedField, String kind) {
        DataObject result = DataObject.empty();
        for (String field : source.keys()) {
            if (fields.contains(field)) {
                result.put(field, source.isNull(field) ? null : source.get(field));
            } else if (!transformedField.equals(field)) {
                throw new IllegalArgumentException("Unsupported onboarding " + kind + " field: " + field
                        + ". The update was not sent.");
            }
        }
        return result;
    }

    private static void copyEmojiProperty(DataObject request, DataObject emoji, String source, String target) {
        if (!request.hasKey(target) && emoji.hasKey(source)) {
            request.put(target, emoji.isNull(source) ? null : emoji.get(source));
        }
    }

    private static void requireOnboardingType(DataObject body, String field, DataType type) {
        if (body.hasKey(field) && !body.isType(field, type)) {
            throw new IllegalArgumentException("Invalid onboarding " + field + ": expected " + type);
        }
    }

    private void validateChannels(String guildId, DataObject object, String key) {
        forEachSnowflake(object, key, channelId -> requireChannel(guildId, channelId));
    }

    private void validateRoles(String guildId, DataObject object, String key) {
        var guild = jda.getGuildById(guildId);
        forEachSnowflake(object, key, id -> {
            if (guild == null || guild.getRoleById(id) == null) {
                throw new IllegalArgumentException("Role is unavailable or belongs to another server: " + id);
            }
        });
    }

    private static void forEachSnowflake(DataObject object, String key, Consumer<String> action) {
        if (!object.hasKey(key) || object.isNull(key)) return;
        if (!object.isType(key, DataType.ARRAY)) {
            throw new IllegalArgumentException(key + " must be an array of Discord snowflake strings");
        }
        var ids = object.getArray(key);
        for (int i = 0; i < ids.length(); i++) {
            if (!ids.isType(i, DataType.STRING) || !DiscordSnowflake.isValid(ids.getString(i))) {
                throw new IllegalArgumentException(key + "[" + i + "] must be a Discord snowflake string");
            }
            action.accept(DiscordSnowflake.canonicalize(ids.getString(i)));
        }
    }

    private static void forEachObject(DataObject object, String key, Consumer<DataObject> action) {
        if (!object.hasKey(key) || object.isNull(key)) return;
        if (!object.isType(key, DataType.ARRAY)) {
            throw new IllegalArgumentException(key + " must be an array of objects");
        }
        var entries = object.getArray(key);
        for (int i = 0; i < entries.length(); i++) {
            if (!entries.isType(i, DataType.OBJECT)) {
                throw new IllegalArgumentException(key + "[" + i + "] must be an object");
            }
            action.accept(entries.getObject(i));
        }
    }

    private static DataObject fields(String argument, String json, Set<String> allowed, int limit) {
        if (json == null || json.length() > limit) {
            throw new IllegalArgumentException(argument + " must be a JSON object of at most " + limit + " characters");
        }
        DataObject body = DiscordRest.parseArgumentObject(argument, json);
        if (body.keys().isEmpty() || !allowed.containsAll(body.keys())) {
            throw new IllegalArgumentException(argument + " must contain one or more supported fields: " + allowed);
        }
        return body;
    }
    @Tool(name = "get_guild_soundboard_sound", description = "Get soundboard sound metadata for a server")
    public String getGuildSoundboardSound(
            @ToolParam(description = "Discord server ID", required = false) String guildId,
            @ToolParam(description = "Soundboard sound ID") String soundId) {
        return request(Method.GET, SOUND, null, getGuildId(guildId), soundId);
    }

    @Tool(name = "edit_guild_soundboard_sound", description = "Edit a server soundboard sound's name or volume")
    public String editGuildSoundboardSound(
            @ToolParam(description = "Discord server ID", required = false) String guildId,
            @ToolParam(description = "Soundboard sound ID") String soundId,
            @ToolParam(description = "New sound name", required = false) String name,
            @ToolParam(description = "New volume from 0 to 1", required = false) Double volume) {
        DataObject body = DataObject.empty();
        if (name != null && !name.isBlank()) body.put("name", name);
        if (volume != null) body.put("volume", soundVolume(volume));
        if (body.keys().isEmpty()) throw new IllegalArgumentException("Supply a name or volume");
        return request(Method.PATCH, SOUND, body, getGuildId(guildId), soundId);
    }

    @Tool(name = "delete_guild_soundboard_sound", description = "Delete a soundboard sound from a server")
    public String deleteGuildSoundboardSound(
            @ToolParam(description = "Discord server ID", required = false) String guildId,
            @ToolParam(description = "Soundboard sound ID") String soundId) {
        request(Method.DELETE, SOUND, null, getGuildId(guildId), soundId);
        return "Deleted soundboard sound " + soundId;
    }
}
