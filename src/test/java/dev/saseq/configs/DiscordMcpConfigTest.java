package dev.saseq.configs;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.SelfUser;
import net.dv8tion.jda.api.utils.MemberCachePolicy;
import net.dv8tion.jda.api.utils.ChunkingFilter;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.CsvSource;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.RETURNS_SELF;
import net.dv8tion.jda.api.requests.GatewayIntent;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallbackProvider;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DiscordMcpConfigTest {
    @ParameterizedTest
    @ValueSource(strings = {"", "012345678901234567"})
    void memberCachingAndChunkingRespectGuildScope(String allowedGuilds) throws InterruptedException {
        JDABuilder builder = mock(JDABuilder.class, RETURNS_SELF);
        JDA jda = mock(JDA.class);
        SelfUser bot = mock(SelfUser.class);
        when(bot.getId()).thenReturn("32345678901234567");
        when(jda.getSelfUser()).thenReturn(bot);
        when(builder.build()).thenReturn(jda);
        when(jda.awaitReady()).thenReturn(jda);
        try (var factory = mockStatic(JDABuilder.class)) {
            factory.when(() -> JDABuilder.createDefault("test-token")).thenReturn(builder);
            new DiscordMcpConfig().jda("test-token", "", "false", allowedGuilds, "", "", "true", "");
        }
        ArgumentCaptor<MemberCachePolicy> cache = ArgumentCaptor.forClass(MemberCachePolicy.class);
        ArgumentCaptor<ChunkingFilter> chunking = ArgumentCaptor.forClass(ChunkingFilter.class);
        verify(builder).setMemberCachePolicy(cache.capture());
        verify(builder).setChunkingFilter(chunking.capture());
        Guild guild = mock(Guild.class);
        Member member = mock(Member.class);
        when(member.getGuild()).thenReturn(guild);
        when(guild.getId()).thenReturn("12345678901234567");
        assertThat(cache.getValue().cacheMember(member)).isTrue();
        assertThat(chunking.getValue().filter(12345678901234567L)).isTrue();
        when(guild.getId()).thenReturn("22345678901234567");
        assertThat(cache.getValue().cacheMember(member)).isEqualTo(allowedGuilds.isEmpty());
        assertThat(chunking.getValue().filter(22345678901234567L)).isEqualTo(allowedGuilds.isEmpty());
    }

    @Test
    void defaultStartupKeepsTheExistingMemberCacheProfile() throws InterruptedException {
        JDABuilder builder = mock(JDABuilder.class, RETURNS_SELF);
        JDA jda = mock(JDA.class);
        SelfUser bot = mock(SelfUser.class);
        when(bot.getId()).thenReturn("32345678901234567");
        when(jda.getSelfUser()).thenReturn(bot);
        when(builder.build()).thenReturn(jda);
        when(jda.awaitReady()).thenReturn(jda);
        try (var factory = mockStatic(JDABuilder.class)) {
            factory.when(() -> JDABuilder.createDefault("test-token")).thenReturn(builder);
            new DiscordMcpConfig().jda("test-token", "", "false", "", "", "", "false", "");
        }
        verify(builder).setMemberCachePolicy(MemberCachePolicy.DEFAULT);
        verify(builder).setChunkingFilter(ChunkingFilter.NONE);
    }

    @ParameterizedTest
    @CsvSource({"yes, false, DISCORD_MCP_CACHE_ALL_MEMBERS", "on, false, DISCORD_MCP_CACHE_ALL_MEMBERS",
            "1, false, DISCORD_MCP_CACHE_ALL_MEMBERS", "ture, false, DISCORD_MCP_CACHE_ALL_MEMBERS",
            "false, 1, DISCORD_MCP_ENABLE_RICH_MESSAGES"})
    void invalidOptInReportsTheNamedErrorOnStderrBeforeConnecting(String cache, String rich, String setting) {
        PrintStream original = System.err;
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try {
            System.setErr(new PrintStream(output, true, StandardCharsets.UTF_8));
            assertThatThrownBy(() -> new DiscordMcpConfig().jda("", "", "false", "", "", "", cache, rich))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage(setting + " must be true, false, or empty");
        } finally {
            System.setErr(original);
        }
        assertThat(output.toString(StandardCharsets.UTF_8))
                .contains("ERROR: " + setting + " must be true, false, or empty");
    }

    @Test
    void cacheOptInRetainsFalseDefaultsAndLiteralTrueSupport() {
        String name = "DISCORD_MCP_CACHE_ALL_MEMBERS";
        assertThat(DiscordMcpConfig.parseBooleanOptIn(null, name)).isFalse();
        assertThat(DiscordMcpConfig.parseBooleanOptIn("", name)).isFalse();
        assertThat(DiscordMcpConfig.parseBooleanOptIn("  ", name)).isFalse();
        assertThat(DiscordMcpConfig.parseBooleanOptIn(" FALSE ", name)).isFalse();
        assertThat(DiscordMcpConfig.parseBooleanOptIn(" TrUe ", name)).isTrue();
    }

    @Test
    void awaitReadyFailureShutsDownTheBuiltClient() throws InterruptedException {
        JDA jda = mock(JDA.class);
        RuntimeException failure = new IllegalStateException("login failed");
        when(jda.awaitReady()).thenThrow(failure);

        assertThatThrownBy(() -> DiscordMcpConfig.awaitReady(jda))
                .isSameAs(failure);
        verify(jda).shutdownNow();
    }

    @Test
    void botIdentityMismatchShutsDownTheReadyClient() {
        JDA jda = mock(JDA.class);

        assertThatThrownBy(() -> DiscordMcpConfig.verifyBotIdentity(
                jda, "12345678901234567", "22345678901234567"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("mismatch");
        verify(jda).shutdownNow();
    }

    @Test
    void lateAccessPolicyValidationUsesSpringBootsNormalFailurePath() {
        ToolCallbackProvider rawProvider = mock(ToolCallbackProvider.class);
        when(rawProvider.getToolCallbacks()).thenReturn(new org.springframework.ai.tool.ToolCallback[0]);
        McpAccessPolicy policy = new McpAccessPolicy(mock(JDA.class), new ObjectMapper(),
                "12345678901234567", "missing_tool", "", "");
        assertThatThrownBy(() -> DiscordMcpConfig.applyAccessPolicy(policy, rawProvider))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unknown tools");
    }

    @Test
    void unexpectedToolSurfaceFailureUsesSpringBootsNormalFailurePath() {
        ToolCallbackProvider rawProvider = mock(ToolCallbackProvider.class);
        when(rawProvider.getToolCallbacks()).thenThrow(new IllegalArgumentException("broken surface"));
        McpAccessPolicy policy = new McpAccessPolicy(mock(JDA.class), new ObjectMapper(),
                "12345678901234567", "", "", "");
        PrintStream original = System.err;
        ByteArrayOutputStream output = new ByteArrayOutputStream();

        try {
            System.setErr(new PrintStream(output, true, StandardCharsets.UTF_8));
            assertThatThrownBy(() -> DiscordMcpConfig.applyAccessPolicy(policy, rawProvider))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("broken surface");
        } finally {
            System.setErr(original);
        }
        assertThat(output.toString(StandardCharsets.UTF_8))
                .contains("ERROR: Discord tool access policy could not initialize: broken surface");
    }

    @Test
    void expectedBotIdentityIsOptionalButExactWhenConfigured() {
        assertThat(DiscordMcpConfig.normalizeExpectedBotId(null)).isNull();
        assertThat(DiscordMcpConfig.normalizeExpectedBotId("  ")).isNull();
        assertThat(DiscordMcpConfig.botIdMatches(null, "12345678901234567")).isTrue();
        assertThat(DiscordMcpConfig.normalizeExpectedBotId(" 012345678901234567 "))
                .isEqualTo("12345678901234567");
        assertThat(DiscordMcpConfig.botIdMatches("12345678901234567",
                "12345678901234567")).isTrue();
        assertThat(DiscordMcpConfig.botIdMatches("22345678901234567",
                "12345678901234567")).isFalse();
        assertThatThrownBy(() -> DiscordMcpConfig.normalizeExpectedBotId("not-an-id"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("nonzero 17-20 digit");
        assertThatThrownBy(() -> DiscordMcpConfig.normalizeExpectedBotId("00000000000000000"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("nonzero 17-20 digit");
        assertThatThrownBy(() -> DiscordMcpConfig.normalizeExpectedBotId("99999999999999999999"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("nonzero 17-20 digit");
    }

    @Test
    void gatewayIntentsStayAtTheCapabilitiesTheServerUses() {
        assertThat(DiscordMcpConfig.parseBooleanOptIn(null, "DISCORD_MCP_ENABLE_MESSAGE_CONTENT")).isFalse();
        assertThat(DiscordMcpConfig.parseBooleanOptIn("   ", "DISCORD_MCP_ENABLE_MESSAGE_CONTENT")).isFalse();
        assertThat(DiscordMcpConfig.parseBooleanOptIn("FALSE", "DISCORD_MCP_ENABLE_MESSAGE_CONTENT")).isFalse();
        assertThat(DiscordMcpConfig.parseBooleanOptIn(" True ", "DISCORD_MCP_ENABLE_MESSAGE_CONTENT")).isTrue();
        assertThatThrownBy(() -> DiscordMcpConfig.parseBooleanOptIn("yes", "DISCORD_MCP_ENABLE_MESSAGE_CONTENT"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("true, false, or empty");

        assertThat(DiscordMcpConfig.requiredGatewayIntents(false)).containsExactlyInAnyOrder(
                GatewayIntent.GUILD_MEMBERS,
                GatewayIntent.GUILD_VOICE_STATES,
                GatewayIntent.SCHEDULED_EVENTS);
        assertThat(DiscordMcpConfig.requiredGatewayIntents(true)).containsExactlyInAnyOrder(
                GatewayIntent.GUILD_MEMBERS,
                GatewayIntent.GUILD_VOICE_STATES,
                GatewayIntent.MESSAGE_CONTENT,
                GatewayIntent.SCHEDULED_EVENTS);
    }
}
