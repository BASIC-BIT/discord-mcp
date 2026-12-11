package dev.saseq.configs;

import dev.saseq.DiscordSnowflake;
import dev.saseq.services.DiscordService;
import dev.saseq.services.ApplicationCommandService;
import dev.saseq.services.GuildOperationsService;
import dev.saseq.services.MessageService;
import dev.saseq.services.UserService;
import dev.saseq.services.ChannelService;
import dev.saseq.services.CategoryService;
import dev.saseq.services.WebhookService;
import dev.saseq.services.ThreadService;
import dev.saseq.services.ModerationService;
import dev.saseq.services.RoleService;
import dev.saseq.services.VoiceChannelService;
import dev.saseq.services.ScheduledEventService;
import dev.saseq.services.InviteService;
import dev.saseq.services.ChannelPermissionService;
import dev.saseq.services.EmojiService;
import dev.saseq.services.ForumService;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.dv8tion.jda.api.utils.ChunkingFilter;
import net.dv8tion.jda.api.utils.MemberCachePolicy;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.EnumSet;
import java.util.Set;

@Configuration
public class DiscordMcpConfig {
    @Bean
    public ToolCallbackProvider discordTools(DiscordService discordService,
                                             MessageService messageService,
                                             UserService userService,
                                             ChannelService channelService,
                                             CategoryService categoryService,
                                             WebhookService webhookService,
                                             ThreadService threadService,
                                             RoleService roleService,
                                             ModerationService moderationService,
                                             VoiceChannelService voiceChannelService,
                                             ScheduledEventService scheduledEventService,
                                             InviteService inviteService,
                                             ChannelPermissionService channelPermissionService,
                                             EmojiService emojiService,
                                             ForumService forumService,
                                             GuildOperationsService guildOperationsService,
                                             ApplicationCommandService applicationCommandService,
                                             McpAccessPolicy accessPolicy) {
        ToolCallbackProvider rawProvider = MethodToolCallbackProvider.builder().toolObjects(
                discordService,
                messageService,
                userService,
                channelService,
                categoryService,
                webhookService,
                threadService,
                roleService,
                moderationService,
                voiceChannelService,
                scheduledEventService,
                inviteService,
                channelPermissionService,
                emojiService,
                forumService,
                guildOperationsService,
                applicationCommandService
        ).build();
        return applyAccessPolicy(accessPolicy, rawProvider);
    }

    static ToolCallbackProvider applyAccessPolicy(McpAccessPolicy accessPolicy,
                                                   ToolCallbackProvider rawProvider) {
        try {
            return accessPolicy.apply(rawProvider);
        } catch (McpAccessPolicy.PolicyStartupException error) {
            throw error;
        } catch (RuntimeException error) {
            System.err.println("ERROR: Discord tool access policy could not initialize: "
                    + (error.getMessage() != null
                        ? error.getMessage() : error.getClass().getSimpleName()));
            throw error;
        }
    }

    @Bean
    public JDA jda(@Value("${DISCORD_TOKEN:}") String token,
                   @Value("${DISCORD_EXPECTED_BOT_ID:}") String expectedBotId,
                   @Value("${DISCORD_MCP_ENABLE_MESSAGE_CONTENT:}")
                   String enableMessageContent,
                   @Value("${DISCORD_MCP_ALLOWED_GUILDS:}") String allowedGuilds,
                   @Value("${DISCORD_MCP_ALLOWED_TOOLS:}") String allowedTools,
                   @Value("${DISCORD_GUILD_ID:}") String defaultGuildId,
                   @Value("${DISCORD_MCP_CACHE_ALL_MEMBERS:}") String cacheAllMembersValue)
            throws InterruptedException {
        McpAccessPolicy.validateConfiguration(allowedGuilds, allowedTools, defaultGuildId);
        boolean messageContentEnabled;
        boolean cacheAllMembers;
        try {
            messageContentEnabled = parseBooleanOptIn(enableMessageContent, "DISCORD_MCP_ENABLE_MESSAGE_CONTENT");
            cacheAllMembers = parseBooleanOptIn(cacheAllMembersValue, "DISCORD_MCP_CACHE_ALL_MEMBERS");
        } catch (IllegalArgumentException error) {
            System.err.println("ERROR: " + error.getMessage());
            throw error;
        }
        if (token == null || token.isEmpty()) {
            System.err.println("ERROR: The environment variable DISCORD_TOKEN is not set. Please set it to run the application properly.");
            throw new IllegalStateException("DISCORD_TOKEN is not set");
        }
        String normalizedExpectedBotId;
        try {
            normalizedExpectedBotId = normalizeExpectedBotId(expectedBotId);
        } catch (IllegalArgumentException error) {
            System.err.println("ERROR: " + error.getMessage());
            throw error;
        }
        Set<String> cacheGuildIds = McpAccessPolicy.parseGuildCsv(allowedGuilds);
        MemberCachePolicy memberCachePolicy = MemberCachePolicy.DEFAULT;
        ChunkingFilter chunkingFilter = ChunkingFilter.NONE;
        if (cacheAllMembers) {
            memberCachePolicy = cacheGuildIds.isEmpty() ? MemberCachePolicy.ALL
                    : member -> cacheGuildIds.contains(member.getGuild().getId());
            chunkingFilter = cacheGuildIds.isEmpty() ? ChunkingFilter.ALL
                    : ChunkingFilter.include(cacheGuildIds.stream()
                            .mapToLong(Long::parseUnsignedLong).toArray());
        }
        JDA jda;
        try {
            JDA built = JDABuilder.createDefault(token)
                    .enableIntents(requiredGatewayIntents(messageContentEnabled))
                    .setMemberCachePolicy(memberCachePolicy)
                    .setChunkingFilter(chunkingFilter)
                    .build();
            jda = awaitReady(built);
        } catch (RuntimeException e) {
            // In the default stdio transport, logback writes only to a file so stdout stays a clean
            // MCP channel. That makes a startup failure here invisible to the MCP client, which just
            // sees the process exit and reports an opaque transport error (-32000). Echo an actionable
            // summary to stderr, which MCP clients capture and surface in their logs.
            reportJdaStartupFailure(e);
            throw e;
        }
        verifyBotIdentity(jda, normalizedExpectedBotId, jda.getSelfUser().getId());
        return jda;
    }

    static JDA awaitReady(JDA built) throws InterruptedException {
        try {
            return built.awaitReady();
        } catch (RuntimeException | InterruptedException error) {
            built.shutdownNow();
            throw error;
        }
    }

    private static void reportJdaStartupFailure(Throwable error) {
        StringBuilder chain = new StringBuilder();
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (chain.length() > 0) {
                chain.append(" | ");
            }
            chain.append(t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
        }
        String details = chain.toString();
        String lower = details.toLowerCase();

        System.err.println("ERROR: Could not connect to Discord; the MCP server cannot start.");
        if (lower.contains("token")) {
            System.err.println("  Likely cause: Discord rejected DISCORD_TOKEN (missing, malformed, or reset/revoked).");
            System.err.println("  Fix: create a fresh token in the Discord Developer Portal (Bot -> Reset Token) and set it");
            System.err.println("       WITHOUT surrounding quotes, e.g. DISCORD_TOKEN=abc... (an env-file keeps quotes literally).");
        } else if (lower.contains("intent") || lower.contains("4014")) {
            System.err.println("  Likely cause: a privileged gateway intent is not enabled for this bot.");
            System.err.println("  Fix: in the Discord Developer Portal (Bot -> Privileged Gateway Intents), enable");
            System.err.println("       every privileged intent this deployment requests: Server Members Intent,");
            System.err.println("       plus Message Content Intent when DISCORD_MCP_ENABLE_MESSAGE_CONTENT=true.");
        }
        System.err.println("  Details: " + details);
    }

    static boolean botIdMatches(String expectedBotId, String actualBotId) {
        return expectedBotId == null || actualBotId.equals(expectedBotId);
    }

    static void verifyBotIdentity(JDA jda, String expectedBotId, String actualBotId) {
        if (botIdMatches(expectedBotId, actualBotId)) {
            return;
        }
        jda.shutdownNow();
        System.err.println("ERROR: DISCORD_EXPECTED_BOT_ID does not match the authenticated bot.");
        throw new IllegalStateException("DISCORD_EXPECTED_BOT_ID mismatch");
    }

    static String normalizeExpectedBotId(String expectedBotId) {
        if (expectedBotId == null || expectedBotId.isBlank()) {
            return null;
        }
        String normalized = expectedBotId.trim();
        if (!DiscordSnowflake.isValid(normalized)) {
            throw new IllegalArgumentException(
                    "DISCORD_EXPECTED_BOT_ID must be a nonzero 17-20 digit Discord snowflake");
        }
        return DiscordSnowflake.canonicalize(normalized);
    }

    static Set<GatewayIntent> requiredGatewayIntents(boolean enableMessageContent) {
        Set<GatewayIntent> intents = EnumSet.of(
                GatewayIntent.GUILD_MEMBERS,
                GatewayIntent.GUILD_VOICE_STATES,
                GatewayIntent.SCHEDULED_EVENTS);
        if (enableMessageContent) {
            intents.add(GatewayIntent.MESSAGE_CONTENT);
        }
        return Set.copyOf(intents);
    }

    static boolean parseBooleanOptIn(String value, String variableName) {
        if (value == null || value.isBlank() || "false".equalsIgnoreCase(value.trim())) {
            return false;
        }
        if ("true".equalsIgnoreCase(value.trim())) {
            return true;
        }
        String message = variableName + " must be true, false, or empty";
        throw new IllegalArgumentException(message);
    }
}
