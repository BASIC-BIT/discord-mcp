package dev.saseq.configs;

import dev.saseq.services.CategoryService;
import dev.saseq.services.ChannelPermissionService;
import dev.saseq.services.ChannelService;
import dev.saseq.services.DiscordService;
import dev.saseq.services.ApplicationCommandService;
import dev.saseq.services.GuildOperationsService;
import dev.saseq.services.EmojiService;
import dev.saseq.services.ForumService;
import dev.saseq.services.InviteService;
import dev.saseq.services.MessageService;
import dev.saseq.services.ModerationService;
import dev.saseq.services.RoleService;
import dev.saseq.services.ScheduledEventService;
import dev.saseq.services.ThreadService;
import dev.saseq.services.UserService;
import dev.saseq.services.VoiceChannelService;
import dev.saseq.services.WebhookService;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.entities.sticker.GuildSticker;
import net.dv8tion.jda.api.entities.sticker.Sticker;
import net.dv8tion.jda.api.entities.sticker.StickerSnowflake;
import net.dv8tion.jda.api.entities.sticker.StickerUnion;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.requests.RestAction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class McpAccessPolicyTest {
    private static final String ALLOWED_GUILD = "12345678901234567";
    private static final String DENIED_GUILD = "22345678901234567";
    private static final String CHANNEL = "32345678901234567";
    private static final String OTHER_CHANNEL = "42345678901234567";

    @Test
    void unconfiguredPolicyPreservesTheFullProviderAndArguments() {
        AtomicReference<String> received = new AtomicReference<>();
        ToolCallback raw = callback("send_message", schema("channelId", "message"), received);
        McpAccessPolicy policy = policy(mock(JDA.class), "", "", "");

        ToolCallback exposed = only(policy.apply(ToolCallbackProvider.from(raw)));

        assertThat(exposed).isSameAs(raw);
        assertThat(exposed.call("{\"channelId\":123}")).isEqualTo("called");
        assertThat(received).hasValue("{\"channelId\":123}");
    }

    @Test
    void policyParserIsNotTheLayerThatRejectsTheDocumentedFiftyMebibyteUpload() {
        ObjectMapper mapper = McpAccessPolicy.createArgumentObjectMapper(new ObjectMapper());
        assertThat(mapper.tokenStreamFactory().streamReadConstraints().getMaxStringLength())
                .isEqualTo(McpAccessPolicy.MAX_ARGUMENT_STRING_CHARACTERS);
        assertThat(mapper.tokenStreamFactory().streamReadConstraints().getMaxDocumentLength())
                .isEqualTo(McpAccessPolicy.MAX_ARGUMENT_DOCUMENT_CHARACTERS);
    }

    @Test
    void ordinaryToolParserUsesATightStringLimit() {
        ObjectMapper mapper = McpAccessPolicy.createOrdinaryArgumentObjectMapper(
                new ObjectMapper());
        assertThat(mapper.tokenStreamFactory().streamReadConstraints().getMaxStringLength())
                .isEqualTo(McpAccessPolicy.MAX_ORDINARY_ARGUMENT_STRING_CHARACTERS);
        assertThat(mapper.tokenStreamFactory().streamReadConstraints().getMaxDocumentLength())
                .isEqualTo(McpAccessPolicy.MAX_ORDINARY_ARGUMENT_DOCUMENT_CHARACTERS);
    }

    @Test
    void ordinaryToolRejectsAnOversizedTargetStringBeforeDelegation() {
        JDA jda = mock(JDA.class);
        stubChannel(jda, CHANNEL, ALLOWED_GUILD);
        AtomicInteger calls = new AtomicInteger();
        ToolCallback exposed = only(policy(jda, ALLOWED_GUILD, "send_message", "")
                .apply(ToolCallbackProvider.from(countingCallback(
                        "send_message", schema("channelId", "message"), calls))));

        String arguments = "{\"channelId\":\""
                + "1".repeat(McpAccessPolicy.MAX_ORDINARY_ARGUMENT_STRING_CHARACTERS + 1)
                + "\",\"message\":\"hello\"}";
        assertThatThrownBy(() -> exposed.call(arguments))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maximum supported size");
        assertThat(calls).hasValue(0);
    }

    @Test
    void scheduledEventImageUsesTheOrdinaryArgumentLimit() {
        AtomicInteger calls = new AtomicInteger();
        ToolCallback exposed = only(policy(mock(JDA.class), ALLOWED_GUILD,
                "set_guild_scheduled_event_image", "")
                .apply(ToolCallbackProvider.from(countingCallback(
                        "set_guild_scheduled_event_image",
                        schema("guildId", "eventId", "imageUrl", "filePath"), calls))));

        String arguments = "{\"guildId\":\"" + ALLOWED_GUILD
                + "\",\"eventId\":\"52345678901234567\",\"imageUrl\":\""
                + "x".repeat(McpAccessPolicy.MAX_ORDINARY_ARGUMENT_STRING_CHARACTERS + 1)
                + "\"}";
        assertThatThrownBy(() -> exposed.call(arguments))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maximum supported size");
        assertThat(calls).hasValue(0);
    }

    @Test
    void declaredUploadPayloadUsesTheLargeArgumentBudget() {
        JDA jda = mock(JDA.class);
        stubChannel(jda, CHANNEL, ALLOWED_GUILD);
        AtomicInteger calls = new AtomicInteger();
        ToolCallback exposed = only(policy(jda, ALLOWED_GUILD, "send_file", "")
                .apply(ToolCallbackProvider.from(countingCallback(
                        "send_file", schema("channelId", "fileData", "fileName"), calls))));

        String arguments = "{\"channelId\":\"" + CHANNEL + "\",\"fileData\":\""
                + "x".repeat(McpAccessPolicy.MAX_ORDINARY_ARGUMENT_STRING_CHARACTERS + 1)
                + "\",\"fileName\":\"test.bin\"}";
        assertThat(exposed.call(arguments)).isEqualTo("called");
        assertThat(calls).hasValue(1);
    }

    @Test
    void emojiPayloadUsesItsSmallerReviewedBudget() {
        AtomicInteger calls = new AtomicInteger();
        ToolCallback exposed = only(policy(mock(JDA.class), ALLOWED_GUILD, "create_emoji", "")
                .apply(ToolCallbackProvider.from(countingCallback(
                        "create_emoji", schema("guildId", "name", "image"), calls))));

        String arguments = "{\"guildId\":\"" + ALLOWED_GUILD
                + "\",\"name\":\"test\",\"image\":\""
                + "x".repeat(McpAccessPolicy.MAX_EMOJI_PAYLOAD_CHARACTERS + 1) + "\"}";
        assertThatThrownBy(() -> exposed.call(arguments))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maximum supported size");
        assertThat(calls).hasValue(0);
    }

    @Test
    void emojiPayloadRejectsMateriallyMoreThanTheDelegateContract() {
        AtomicInteger calls = new AtomicInteger();
        ToolCallback exposed = only(policy(mock(JDA.class), ALLOWED_GUILD, "create_emoji", "")
                .apply(ToolCallbackProvider.from(countingCallback(
                        "create_emoji", schema("guildId", "name", "image"), calls))));

        String arguments = "{\"guildId\":\"" + ALLOWED_GUILD
                + "\",\"name\":\"test\",\"image\":\"" + "x".repeat(600_000) + "\"}";
        assertThatThrownBy(() -> exposed.call(arguments))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maximum supported size");
        assertThat(calls).hasValue(0);
    }

    @Test
    void largePayloadToolStillRejectsAnOversizedNonPayloadString() {
        JDA jda = mock(JDA.class);
        stubChannel(jda, CHANNEL, ALLOWED_GUILD);
        AtomicInteger calls = new AtomicInteger();
        ToolCallback exposed = only(policy(jda, ALLOWED_GUILD, "send_file", "")
                .apply(ToolCallbackProvider.from(countingCallback(
                        "send_file", schema("channelId", "fileData", "fileName"), calls))));

        String arguments = "{\"channelId\":\"" + CHANNEL
                + "\",\"fileData\":\"small\",\"fileName\":\""
                + "x".repeat(McpAccessPolicy.MAX_ORDINARY_ARGUMENT_STRING_CHARACTERS + 1)
                + "\"}";
        assertThatThrownBy(() -> exposed.call(arguments))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("fileName")
                .hasMessageContaining("maximum supported size");
        assertThat(calls).hasValue(0);
    }

    @Test
    void declaredScalarArgumentRejectsAStructuredValueBeforeDelegation() {
        JDA jda = mock(JDA.class);
        stubChannel(jda, CHANNEL, ALLOWED_GUILD);
        AtomicInteger calls = new AtomicInteger();
        ToolCallback exposed = only(policy(jda, ALLOWED_GUILD, "send_file", "")
                .apply(ToolCallbackProvider.from(countingCallback(
                        "send_file", schema("channelId", "fileData", "fileName"), calls))));

        assertThatThrownBy(() -> exposed.call("{\"channelId\":\"" + CHANNEL
                + "\",\"fileData\":\"small\",\"fileName\":[\"a\",\"a\"]}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("fileName")
                .hasMessageContaining("scalar");
        assertThatThrownBy(() -> exposed.call("{\"channelId\":\"" + CHANNEL
                + "\",\"fileData\":\"small\",\"fileName\":{\"a\":\"a\"}}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("fileName")
                .hasMessageContaining("scalar");
        assertThat(calls).hasValue(0);
    }

    @Test
    void largePayloadToolRejectsAnOversizedNestedPropertyName() {
        JDA jda = mock(JDA.class);
        stubChannel(jda, CHANNEL, ALLOWED_GUILD);
        AtomicInteger calls = new AtomicInteger();
        ToolCallback exposed = only(policy(jda, ALLOWED_GUILD, "send_file", "")
                .apply(ToolCallbackProvider.from(countingCallback(
                        "send_file", schema("channelId", "fileData", "fileName"), calls))));

        // Declared arguments are scalar-only, so an undeclared field is the only container a
        // nested property name can arrive in; its size must still be bounded before reporting.
        String arguments = "{\"channelId\":\"" + CHANNEL
                + "\",\"fileData\":\"small\",\"extra\":{\""
                + "x".repeat(McpAccessPolicy.MAX_ORDINARY_ARGUMENT_STRING_CHARACTERS + 1)
                + "\":1}}";
        assertThatThrownBy(() -> exposed.call(arguments))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("extra")
                .hasMessageContaining("maximum supported size");
        assertThat(calls).hasValue(0);
    }

    @Test
    void largePayloadToolBoundsTopLevelPropertyNamesBeforeReportingThem() {
        JDA jda = mock(JDA.class);
        stubChannel(jda, CHANNEL, ALLOWED_GUILD);
        AtomicInteger calls = new AtomicInteger();
        ToolCallback exposed = only(policy(jda, ALLOWED_GUILD, "send_file", "")
                .apply(ToolCallbackProvider.from(countingCallback(
                        "send_file", schema("channelId", "fileData", "fileName"), calls))));

        String arguments = "{\"channelId\":\"" + CHANNEL + "\",\""
                + "x".repeat(McpAccessPolicy.MAX_ORDINARY_ARGUMENT_STRING_CHARACTERS + 1)
                + "\":1}";
        assertThatThrownBy(() -> exposed.call(arguments))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maximum supported size")
                .satisfies(error -> assertThat(error.getMessage()).hasSizeLessThan(2_000));
        assertThat(calls).hasValue(0);
    }

    @Test
    void valueSizeErrorsAbbreviateLongTopLevelPropertyNames() {
        JDA jda = mock(JDA.class);
        stubChannel(jda, CHANNEL, ALLOWED_GUILD);
        ToolCallback exposed = only(policy(jda, ALLOWED_GUILD, "send_file", "")
                .apply(ToolCallbackProvider.from(callback(
                        "send_file", schema("channelId", "fileData", "fileName"),
                        new AtomicReference<>()))));

        String arguments = "{\"channelId\":\"" + CHANNEL + "\",\""
                + "x".repeat(McpAccessPolicy.MAX_ORDINARY_ARGUMENT_STRING_CHARACTERS)
                + "\":\"" + "y".repeat(McpAccessPolicy.MAX_ORDINARY_ARGUMENT_STRING_CHARACTERS + 1)
                + "\"}";
        assertThatThrownBy(() -> exposed.call(arguments))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maximum supported size")
                .satisfies(error -> assertThat(error.getMessage()).hasSizeLessThan(2_000));
    }

    @Test
    void largeArgumentBudgetRequiresAReviewedToolQualifiedPayload() {
        assertThat(McpAccessPolicy.usesLargeArgumentBudget(
                "send_file", Set.of("channelId", "fileData", "fileName"))).isTrue();
        assertThat(McpAccessPolicy.usesLargeArgumentBudget(
                "create_emoji", Set.of("guildId", "image", "name"))).isTrue();
        assertThat(McpAccessPolicy.usesLargeArgumentBudget(
                "send_message", Set.of("channelId", "image"))).isFalse();
        assertThat(McpAccessPolicy.usesLargeArgumentBudget(
                "send_file", Set.of("channelId", "imageUrl"))).isFalse();
    }

    @Test
    void guildScopeRejectsDuplicateTargetKeysBeforeDelegation() {
        JDA jda = mock(JDA.class);
        stubChannel(jda, CHANNEL, ALLOWED_GUILD);
        AtomicReference<String> received = new AtomicReference<>();
        ToolCallback exposed = only(policy(jda, ALLOWED_GUILD, "send_message", "")
                .apply(ToolCallbackProvider.from(callback("send_message",
                        schema("channelId", "message"), received))));

        assertThatThrownBy(() -> exposed.call("{\"channelId\":\"" + CHANNEL
                + "\",\"channelId\":\"" + OTHER_CHANNEL + "\",\"message\":\"hello\"}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not valid JSON");
        assertThat(received.get()).isNull();
    }

    @Test
    void guildScopeRejectsUndeclaredTopLevelArgumentsBeforeDelegation() {
        JDA jda = mock(JDA.class);
        stubChannel(jda, CHANNEL, ALLOWED_GUILD);
        AtomicReference<String> received = new AtomicReference<>();
        ToolCallback exposed = only(policy(jda, ALLOWED_GUILD, "send_message", "")
                .apply(ToolCallbackProvider.from(callback("send_message",
                        schema("channelId", "message"), received))));

        assertThatThrownBy(() -> exposed.call("{\"channelId\":\"" + CHANNEL
                + "\",\"message\":\"hello\",\"unexpected\":true}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("undeclared")
                .hasMessageContaining("unexpected");
        assertThat(received.get()).isNull();
    }

    @Test
    void ordinaryScopedCallsDelegateTheValidatedCanonicalDocument() {
        JDA jda = mock(JDA.class);
        stubChannel(jda, CHANNEL, ALLOWED_GUILD);
        AtomicReference<String> received = new AtomicReference<>();
        ToolCallback exposed = only(policy(jda, ALLOWED_GUILD, "send_message", "")
                .apply(ToolCallbackProvider.from(callback("send_message",
                        schema("channelId", "message"), received))));

        assertThat(exposed.call("{ \"channelId\" : \"" + CHANNEL
                + "\", \"message\" : \"hello\" } ")).isEqualTo("called");
        assertThat(received).hasValue("{\"channelId\":\"" + CHANNEL
                + "\",\"message\":\"hello\"}");
    }

    @Test
    void exactToolAllowlistFiltersAndRejectsUnknownNames() {
        McpAccessPolicy policy = policy(mock(JDA.class), "", "read_messages", "");
        ToolCallbackProvider filtered = policy.apply(ToolCallbackProvider.from(
                callback("read_messages", schema("channelId"), new AtomicReference<>()),
                callback("send_message", schema("channelId", "message"), new AtomicReference<>())));

        assertThat(filtered.getToolCallbacks())
                .extracting(callback -> callback.getToolDefinition().name())
                .containsExactly("read_messages");

        McpAccessPolicy invalid = policy(mock(JDA.class), "", "missing_tool", "");
        assertThatThrownBy(() -> invalid.apply(filtered))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unknown tools")
                .hasMessageContaining("missing_tool");
    }

    @Test
    void channelTargetMustResolveToAnAllowedGuild() {
        JDA jda = mock(JDA.class);
        stubChannel(jda, CHANNEL, ALLOWED_GUILD);
        stubChannel(jda, OTHER_CHANNEL, DENIED_GUILD);
        AtomicReference<String> received = new AtomicReference<>();
        ToolCallbackProvider provider = ToolCallbackProvider.from(
                callback("send_message", schema("channelId", "message"), received));
        ToolCallback exposed = only(policy(jda, ALLOWED_GUILD, "send_message", "").apply(provider));

        String allowedArguments = "{\"channelId\":\"" + CHANNEL + "\",\"message\":\"hello\"}";
        assertThat(exposed.call(allowedArguments)).isEqualTo("called");
        assertThat(received).hasValue(allowedArguments);

        assertThatThrownBy(() -> exposed.call(
                "{\"channelId\":\"" + OTHER_CHANNEL + "\",\"message\":\"hello\"}"))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("outside the allowed guild scope");
        assertThatThrownBy(() -> exposed.call(
                "{\"channelId\":\"52345678901234567\",\"message\":\"hello\"}"))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("outside the allowed guild scope");
    }

    @Test
    void guildScopeComparesCanonicalSnowflakeValues() {
        JDA jda = mock(JDA.class);
        Guild guild = mock(Guild.class);
        AtomicReference<String> received = new AtomicReference<>();
        when(jda.getGuildById(ALLOWED_GUILD)).thenReturn(guild);
        when(guild.getId()).thenReturn(ALLOWED_GUILD);
        ToolCallback exposed = only(policy(jda, "0" + ALLOWED_GUILD,
                "list_channels", "0" + ALLOWED_GUILD)
                .apply(ToolCallbackProvider.from(callback("list_channels",
                        schema("guildId"), received))));

        String arguments = "{\"guildId\":\"0" + ALLOWED_GUILD + "\"}";
        assertThat(exposed.call(arguments)).isEqualTo("called");
        assertThat(received).hasValue(arguments);
    }

    @Test
    void guildIdOnlyToolDeniesANonAllowlistedGuild() {
        ToolCallback exposed = only(policy(mock(JDA.class), ALLOWED_GUILD,
                "list_channels", "").apply(ToolCallbackProvider.from(
                callback("list_channels", schema("guildId"), new AtomicReference<>()))));

        assertThatThrownBy(() -> exposed.call("{\"guildId\":\"" + DENIED_GUILD + "\"}"))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("outside the allowed guild scope");
    }

    @Test
    void toolContextOverloadEnforcesScopeBeforeDelegation() {
        JDA jda = mock(JDA.class);
        stubChannel(jda, OTHER_CHANNEL, DENIED_GUILD);
        AtomicInteger calls = new AtomicInteger();
        ToolCallback exposed = only(policy(jda, ALLOWED_GUILD, "send_message", "")
                .apply(ToolCallbackProvider.from(countingCallback(
                        "send_message", schema("channelId", "message"), calls))));

        assertThatThrownBy(() -> exposed.call(
                "{\"channelId\":\"" + OTHER_CHANNEL + "\",\"message\":\"hello\"}",
                new ToolContext(Map.of())))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("outside the allowed guild scope");
        assertThat(calls).hasValue(0);
    }

    @Test
    void everySuppliedDeclaredTargetMustStayInsideTheAllowlist() {
        JDA jda = mock(JDA.class);
        stubChannel(jda, CHANNEL, ALLOWED_GUILD);
        stubChannel(jda, OTHER_CHANNEL, DENIED_GUILD);
        ToolCallback exposed = only(policy(jda, ALLOWED_GUILD, "move_channel", "")
                .apply(ToolCallbackProvider.from(callback("move_channel",
                        schema("guildId", "channelId", "categoryId"), new AtomicReference<>()))));

        assertThatThrownBy(() -> exposed.call("{\"guildId\":\"" + ALLOWED_GUILD
                + "\",\"channelId\":\"" + CHANNEL + "\",\"categoryId\":\""
                + OTHER_CHANNEL + "\"}"))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("outside the allowed guild scope");
    }

    @Test
    void emptyOptionalCategoryDetachesAfterAnotherTargetEstablishesScope() {
        JDA jda = mock(JDA.class);
        stubChannel(jda, CHANNEL, ALLOWED_GUILD);
        AtomicReference<String> received = new AtomicReference<>();
        ToolCallback exposed = only(policy(jda, ALLOWED_GUILD, "move_channel", "")
                .apply(ToolCallbackProvider.from(callback("move_channel",
                        schema("channelId", "categoryId"), received))));

        String detachArguments = "{\"channelId\":\"" + CHANNEL
                + "\",\"categoryId\":\"\"}";
        assertThat(exposed.call(detachArguments)).isEqualTo("called");
        assertThat(received).hasValue(detachArguments);

        assertThatThrownBy(() -> exposed.call("{\"categoryId\":\"\"}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("target is required");
    }

    @Test
    void defaultGuildOnlyAppliesToToolsThatDeclareGuildId() {
        McpAccessPolicy policy = policy(mock(JDA.class), ALLOWED_GUILD,
                "list_channels", ALLOWED_GUILD);
        AtomicInteger calls = new AtomicInteger();
        ToolCallback exposed = only(policy.apply(ToolCallbackProvider.from(
                countingCallback("list_channels", schema("guildId"), calls))));

        assertThat(exposed.call("{}")).isEqualTo("called");
        assertThat(calls).hasValue(1);
        assertThat(exposed.call("{\"guildId\":\"\"}")).isEqualTo("called");
        assertThat(calls).hasValue(2);

        McpAccessPolicy channelPolicy = policy(mock(JDA.class), ALLOWED_GUILD,
                "read_messages", ALLOWED_GUILD);
        ToolCallback channelTool = only(channelPolicy.apply(ToolCallbackProvider.from(
                countingCallback("read_messages", schema("channelId"), calls))));
        assertThatThrownBy(() -> channelTool.call("{}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("target is required");
    }

    @Test
    void credentialReturningWebhookToolsRequireExplicitOptInWhenGuildScoped() {
        ToolCallback createWebhook = callback("create_webhook", schema("channelId"),
                new AtomicReference<>());
        ToolCallback listWebhooks = callback("list_webhooks", schema("channelId"),
                new AtomicReference<>());

        ToolCallbackProvider defaultScoped = policy(mock(JDA.class), ALLOWED_GUILD, "", "")
                .apply(ToolCallbackProvider.from(createWebhook, listWebhooks));
        assertThat(defaultScoped.getToolCallbacks()).isEmpty();

        ToolCallbackProvider explicitScoped = policy(mock(JDA.class), ALLOWED_GUILD,
                "create_webhook", "").apply(ToolCallbackProvider.from(createWebhook));
        assertThat(explicitScoped.getToolCallbacks())
                .extracting(callback -> callback.getToolDefinition().name())
                .containsExactly("create_webhook");
    }

    @Test
    void broadcastPublishToolRequiresExplicitOptInWhenGuildScoped() {
        ToolCallback publish = callback("publish_message", schema("channelId", "messageId"),
                new AtomicReference<>());

        assertThat(policy(mock(JDA.class), ALLOWED_GUILD, "", "")
                .apply(ToolCallbackProvider.from(publish))
                .getToolCallbacks()).isEmpty();
        assertThat(policy(mock(JDA.class), ALLOWED_GUILD, "publish_message", "")
                .apply(ToolCallbackProvider.from(publish)).getToolCallbacks())
                .extracting(callback -> callback.getToolDefinition().name())
                .containsExactly("publish_message");
    }

    @Test
    void sendWithCrosspostRequiresTheExistingBroadcastGrant() {
        JDA jda = mock(JDA.class);
        assertThatThrownBy(() -> policy(jda, ALLOWED_GUILD, "", "").requirePublishAccess())
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> policy(jda, "", "send_message", "").requirePublishAccess())
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> policy(jda, "", "", "").requirePublishAccess())
                .isInstanceOf(SecurityException.class);
        policy(jda, ALLOWED_GUILD, "send_message,publish_message", "").requirePublishAccess();
    }

    @Test
    void forwardingRespectsTheReadToolAllowlist() {
        JDA jda = mock(JDA.class);
        assertThatThrownBy(() -> policy(jda, ALLOWED_GUILD, "send_message", "").requireForwardAccess())
                .isInstanceOf(SecurityException.class).hasMessageContaining("get_message");
        policy(jda, ALLOWED_GUILD, "send_message,get_message", "").requireForwardAccess();
        policy(jda, ALLOWED_GUILD, "", "").requireForwardAccess();
    }

    @Test
    void filesystemToolsRequireExplicitOptInWhenGuildScoped() {
        ToolCallback sendFile = callback("send_file",
                schema("channelId", "fileData", "fileName"), new AtomicReference<>());
        ToolCallback download = callback("download_attachment",
                schema("channelId", "messageId", "attachmentId"),
                new AtomicReference<>());

        assertThat(policy(mock(JDA.class), ALLOWED_GUILD, "", "")
                .apply(ToolCallbackProvider.from(sendFile, download))
                .getToolCallbacks()).isEmpty();
        assertThat(policy(mock(JDA.class), ALLOWED_GUILD,
                "send_file,download_attachment", "")
                .apply(ToolCallbackProvider.from(sendFile, download)).getToolCallbacks())
                .extracting(callback -> callback.getToolDefinition().name())
                .containsExactly("send_file", "download_attachment");
    }

    @Test
    void scheduledEventImageRequiresExplicitOptInWhenGuildScoped() {
        ToolCallback setImage = callback("set_guild_scheduled_event_image",
                schema("guildId", "eventId", "imageUrl", "filePath"), new AtomicReference<>());

        assertThat(policy(mock(JDA.class), ALLOWED_GUILD, "", "")
                .apply(ToolCallbackProvider.from(setImage))
                .getToolCallbacks()).isEmpty();
        assertThat(policy(mock(JDA.class), ALLOWED_GUILD,
                "set_guild_scheduled_event_image", "")
                .apply(ToolCallbackProvider.from(setImage)).getToolCallbacks())
                .extracting(callback -> callback.getToolDefinition().name())
                .containsExactly("set_guild_scheduled_event_image");
    }

    @Test
    void inviteCreationRequiresExplicitOptInWhenGuildScoped() {
        ToolCallback createInvite = callback("create_invite",
                schema("guildId", "channelId", "maxAge", "maxUses", "temporary", "unique"),
                new AtomicReference<>());
        ToolCallback listInvites = callback("list_invites", schema("guildId"),
                new AtomicReference<>());

        assertThat(policy(mock(JDA.class), ALLOWED_GUILD, "", "")
                .apply(ToolCallbackProvider.from(createInvite, listInvites))
                .getToolCallbacks()).isEmpty();
        assertThat(policy(mock(JDA.class), ALLOWED_GUILD,
                "create_invite,list_invites", "")
                .apply(ToolCallbackProvider.from(createInvite, listInvites)).getToolCallbacks())
                .extracting(callback -> callback.getToolDefinition().name())
                .containsExactly("create_invite", "list_invites");
    }

    @Test
    void explicitlyScopedInviteSchemaMustDeclarePolicyRequiredBounds() {
        ToolCallback createInvite = callback("create_invite", schema("guildId", "channelId"),
                new AtomicReference<>());

        assertThatThrownBy(() -> policy(mock(JDA.class), ALLOWED_GUILD,
                "create_invite", "").apply(ToolCallbackProvider.from(createInvite)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("create_invite")
                .hasMessageContaining("maxAge")
                .hasMessageContaining("maxUses");
    }

    @Test
    void scopedInviteDefinitionAdvertisesPolicyRequiredBounds() {
        ToolCallback createInvite = callback("create_invite",
                schema("guildId", "channelId", "maxAge", "maxUses", "temporary", "unique"),
                new AtomicReference<>());

        ToolCallback exposed = only(policy(mock(JDA.class), ALLOWED_GUILD,
                "create_invite", "").apply(ToolCallbackProvider.from(createInvite)));

        assertThat(exposed.getToolDefinition().description())
                .contains("guild-scoped")
                .contains("maxAge")
                .contains("maxUses");
        JsonNode scopedSchema = new ObjectMapper().readTree(
                exposed.getToolDefinition().inputSchema());
        assertThat(scopedSchema.get("required").toString())
                .contains("maxAge")
                .contains("maxUses");
        assertThat(scopedSchema.get("properties").get("maxAge").get("description").asText())
                .contains("positive integer")
                .contains("0 is rejected");
        assertThat(scopedSchema.get("properties").get("maxUses").get("description").asText())
                .contains("positive integer")
                .contains("0 is rejected");
    }

    @Test
    void guildOnlyToolSchemaRequiresGuildWhenNoDefaultExists() {
        ToolCallback listChannels = callback("list_channels", schema("guildId"),
                new AtomicReference<>());

        ToolCallback withoutDefault = only(policy(mock(JDA.class), ALLOWED_GUILD,
                "list_channels", "").apply(ToolCallbackProvider.from(listChannels)));
        ToolCallback withDefault = only(policy(mock(JDA.class), ALLOWED_GUILD,
                "list_channels", ALLOWED_GUILD).apply(ToolCallbackProvider.from(listChannels)));

        JsonNode withoutDefaultSchema = new ObjectMapper().readTree(
                withoutDefault.getToolDefinition().inputSchema());
        JsonNode withDefaultSchema = new ObjectMapper().readTree(
                withDefault.getToolDefinition().inputSchema());
        assertThat(withoutDefaultSchema.get("required").toString()).contains("guildId");
        assertThat(withDefaultSchema.get("required")).isNull();
    }

    @Test
    void mixedTargetToolSchemaRequiresGuildWhenNoDefaultExists() {
        ToolCallback deleteChannel = callback("delete_channel",
                schema("guildId", "channelId", "reason"), new AtomicReference<>());

        ToolCallback withoutDefault = only(policy(mock(JDA.class), ALLOWED_GUILD,
                "delete_channel", "").apply(ToolCallbackProvider.from(deleteChannel)));
        ToolCallback withDefault = only(policy(mock(JDA.class), ALLOWED_GUILD,
                "delete_channel", ALLOWED_GUILD).apply(ToolCallbackProvider.from(deleteChannel)));

        JsonNode withoutDefaultSchema = new ObjectMapper().readTree(
                withoutDefault.getToolDefinition().inputSchema());
        JsonNode withDefaultSchema = new ObjectMapper().readTree(
                withDefault.getToolDefinition().inputSchema());
        assertThat(withoutDefaultSchema.get("required").toString()).contains("guildId");
        assertThat(withDefaultSchema.get("required")).isNull();
    }

    @Test
    void guildScopedInviteCreationRequiresFiniteAgeAndUseBounds() {
        JDA jda = mock(JDA.class);
        stubChannel(jda, CHANNEL, ALLOWED_GUILD);
        AtomicReference<String> received = new AtomicReference<>();
        ToolCallback createInvite = callback("create_invite",
                schema("guildId", "channelId", "maxAge", "maxUses", "temporary", "unique"),
                received);
        ToolCallback exposed = only(policy(jda, ALLOWED_GUILD, "create_invite", "")
                .apply(ToolCallbackProvider.from(createInvite)));

        assertThatThrownBy(() -> exposed.call("{\"guildId\":\"" + ALLOWED_GUILD
                + "\",\"channelId\":\"" + CHANNEL + "\"}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxAge")
                .hasMessageContaining("explicitly set");
        assertThatThrownBy(() -> exposed.call("{\"guildId\":\"" + ALLOWED_GUILD
                + "\",\"channelId\":\"" + CHANNEL
                + "\",\"maxAge\":\"0\",\"maxUses\":\"10\"}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxAge")
                .hasMessageContaining("positive integer");
        assertThatThrownBy(() -> exposed.call("{\"guildId\":\"" + ALLOWED_GUILD
                + "\",\"channelId\":\"" + CHANNEL
                + "\",\"maxAge\":\"86400\",\"maxUses\":\"0\"}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxUses")
                .hasMessageContaining("positive integer");
        assertThatThrownBy(() -> exposed.call("{\"guildId\":\"" + ALLOWED_GUILD
                + "\",\"channelId\":\"" + CHANNEL
                + "\",\"maxAge\":\"999999999999999999999\",\"maxUses\":\"10\"}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxAge")
                .hasMessageContaining("positive integer")
                .hasMessageNotContaining("at most 20 characters");

        String bounded = "{\"guildId\":\"" + ALLOWED_GUILD
                + "\",\"channelId\":\"" + CHANNEL
                + "\",\"maxAge\":\"86400\",\"maxUses\":\"10\"}";
        assertThat(exposed.call(bounded)).isEqualTo("called");
        assertThat(received).hasValue(bounded);

        String numericBounds = "{\"guildId\":\"" + ALLOWED_GUILD
                + "\",\"channelId\":\"" + CHANNEL
                + "\",\"maxAge\":86400,\"maxUses\":10}";
        assertThat(exposed.call(numericBounds)).isEqualTo("called");
        assertThat(received.get()).contains("\"maxAge\":\"86400\"")
                .contains("\"maxUses\":\"10\"");

        String channelOnly = "{\"channelId\":\"" + CHANNEL
                + "\",\"maxAge\":\"86400\",\"maxUses\":\"10\"}";
        assertThat(exposed.call(channelOnly)).isEqualTo("called");
        assertThat(received.get()).contains("\"guildId\":\"" + ALLOWED_GUILD + "\"");
    }

    @Test
    void realCredentialToolSchemasRemainExplicitlyExportable() {
        ToolCallbackProvider scoped = policy(mock(JDA.class), ALLOWED_GUILD,
                "create_invite,list_invites,create_webhook,list_webhooks", "")
                .apply(realToolProvider());

        assertThat(Arrays.stream(scoped.getToolCallbacks())
                .map(callback -> callback.getToolDefinition().name()).sorted().toList())
                .containsExactly("create_invite", "create_webhook",
                        "list_invites", "list_webhooks");
    }

    @Test
    void guildScopeHidesUnresolvableToolsUnlessTheyWereExplicitlyRequested() {
        ToolCallback global = callback("send_private_message", schema("userId", "message"),
                new AtomicReference<>());
        ToolCallback scoped = callback("send_message", schema("channelId", "message"),
                new AtomicReference<>());

        ToolCallbackProvider automatic = policy(mock(JDA.class), ALLOWED_GUILD, "", "")
                .apply(ToolCallbackProvider.from(global, scoped));
        assertThat(automatic.getToolCallbacks())
                .extracting(callback -> callback.getToolDefinition().name())
                .containsExactly("send_message");

        McpAccessPolicy explicit = policy(mock(JDA.class), ALLOWED_GUILD,
                "send_private_message", "");
        assertThatThrownBy(() -> explicit.apply(ToolCallbackProvider.from(global, scoped)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("no guild-resolvable target")
                .hasMessageContaining("send_private_message");
    }

    @Test
    void malformedConfigurationAndTargetTypesFailClosed() {
        assertThatThrownBy(() -> policy(mock(JDA.class), "not-an-id", "", ""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("17-20 digit");
        assertThatThrownBy(() -> policy(mock(JDA.class), "00000000000000000", "", ""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("17-20 digit");
        assertThatThrownBy(() -> policy(mock(JDA.class), "99999999999999999999", "", ""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("17-20 digit");
        assertThatThrownBy(() -> policy(mock(JDA.class), "", "   ", ""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("empty entry");
        assertThatThrownBy(() -> policy(mock(JDA.class), ALLOWED_GUILD, "", DENIED_GUILD))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must be in DISCORD_MCP_ALLOWED_GUILDS");
        assertThatThrownBy(() -> policy(mock(JDA.class), ALLOWED_GUILD, "",
                " " + ALLOWED_GUILD + " "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("surrounding whitespace");

        ToolCallback exposed = only(policy(mock(JDA.class), ALLOWED_GUILD,
                "list_channels", "").apply(ToolCallbackProvider.from(
                callback("list_channels", schema("guildId"), new AtomicReference<>()))));
        assertThatThrownBy(() -> exposed.call("{\"guildId\":12345678901234567}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("JSON string");
        assertThatThrownBy(() -> exposed.call("[]"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("JSON object");
        assertThatThrownBy(() -> exposed.call("{\"guildId\":\"123456789012345678901\"}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at most 20 characters");
    }

    @Test
    void threadTargetsResolveThroughTheThreadChannelFallback() {
        JDA jda = mock(JDA.class);
        ThreadChannel thread = mock(ThreadChannel.class);
        Guild guild = mock(Guild.class);
        when(jda.getThreadChannelById(CHANNEL)).thenReturn(thread);
        when(thread.getGuild()).thenReturn(guild);
        when(guild.getId()).thenReturn(ALLOWED_GUILD);
        ToolCallback exposed = only(policy(jda, ALLOWED_GUILD, "read_messages", "")
                .apply(ToolCallbackProvider.from(callback("read_messages", schema("channelId"),
                        new AtomicReference<>()))));

        assertThat(exposed.call("{\"channelId\":\"" + CHANNEL + "\"}"))
                .isEqualTo("called");
    }

    @Test
    void incomingReadToolsValidateChannelAndThreadGuildsBeforeDelegating() {
        for (String name : new String[]{"search_messages", "get_message_replies", "list_threads", "get_thread_info"}) {
            String field = name.equals("get_thread_info") ? "threadId" : "channelId";
            JDA jda = mock(JDA.class);
            ThreadChannel thread = mock(ThreadChannel.class);
            Guild guild = mock(Guild.class);
            when(jda.getThreadChannelById(CHANNEL)).thenReturn(thread);
            when(thread.getGuild()).thenReturn(guild);
            when(guild.getId()).thenReturn(ALLOWED_GUILD);
            AtomicInteger calls = new AtomicInteger();
            ToolCallback tool = only(policy(jda, ALLOWED_GUILD, name, "")
                    .apply(ToolCallbackProvider.from(countingCallback(name, schema(field), calls))));
            String arguments = "{\"" + field + "\":\"" + CHANNEL + "\"}";
            assertThat(tool.call(arguments)).isEqualTo("called");
            when(guild.getId()).thenReturn(DENIED_GUILD);
            assertThatThrownBy(() -> tool.call(arguments)).isInstanceOf(SecurityException.class);
            assertThat(calls.get()).isEqualTo(1);
        }
    }

    @Test
    void futureChannelShapedArgumentsFailStartupReviewClosed() {
        assertThatThrownBy(() -> policy(mock(JDA.class), ALLOWED_GUILD,
                "future_forum_tool", "").apply(ToolCallbackProvider.from(
                callback("future_forum_tool", schema("destinationForumPostId"),
                        new AtomicReference<>()))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unreviewed Discord channel targets")
                .hasMessageContaining("destinationForumPostId");
    }

    @Test
    void futureUnreviewedArgumentsFailStartupReviewClosed() {
        McpAccessPolicy defaultPolicy = policy(mock(JDA.class), ALLOWED_GUILD, "",
                ALLOWED_GUILD);
        ToolCallbackProvider omitted = defaultPolicy.apply(ToolCallbackProvider.from(
                callback("future_target_tool", schema("guildId", "parentId"),
                        new AtomicReference<>())));
        assertThat(omitted.getToolCallbacks()).isEmpty();

        McpAccessPolicy policy = policy(mock(JDA.class), ALLOWED_GUILD,
                "future_target_tool", ALLOWED_GUILD);

        assertThatThrownBy(() -> policy.apply(ToolCallbackProvider.from(
                callback("future_target_tool", schema("guildId", "parentId"),
                        new AtomicReference<>()))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unreviewed arguments")
                .hasMessageContaining("parentId");

        assertThatThrownBy(() -> policy.apply(ToolCallbackProvider.from(
                callback("future_target_tool", schema("guildId", "targetId"),
                        new AtomicReference<>()))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unreviewed arguments")
                .hasMessageContaining("targetId");

        assertThatThrownBy(() -> policy.apply(ToolCallbackProvider.from(
                callback("future_target_tool", schema("guildId", "destinationIds"),
                        new AtomicReference<>()))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unreviewed arguments")
                .hasMessageContaining("destinationIds");

        assertThatThrownBy(() -> policy.apply(ToolCallbackProvider.from(
                callback("future_target_tool", schema("guildId", "id", "parent_id"),
                        new AtomicReference<>()))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unreviewed arguments")
                .hasMessageContaining("id")
                .hasMessageContaining("parent_id");

        ToolCallbackProvider scalarAliasOmitted = policy(mock(JDA.class), ALLOWED_GUILD,
                "", "").apply(ToolCallbackProvider.from(callback(
                        "send_message", schema("channelId", "message", "inviteCode"),
                        new AtomicReference<>())));
        assertThat(scalarAliasOmitted.getToolCallbacks()).isEmpty();

        assertThatThrownBy(() -> policy(mock(JDA.class), ALLOWED_GUILD,
                "send_message", "").apply(ToolCallbackProvider.from(callback(
                        "send_message", schema("channelId", "message", "inviteCode"),
                        new AtomicReference<>()))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unreviewed arguments")
                .hasMessageContaining("inviteCode");

        assertThatThrownBy(() -> policy(mock(JDA.class), ALLOWED_GUILD,
                "future_structured_tool", ALLOWED_GUILD).apply(ToolCallbackProvider.from(
                callback("future_structured_tool", structuredSchema("target", "object"),
                        new AtomicReference<>()))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unreviewed structured arguments")
                .hasMessageContaining("target");
    }

    @Test
    void guildTargetsMustDeclareStringSchemaTypesAtStartup() {
        McpAccessPolicy policy = policy(mock(JDA.class), ALLOWED_GUILD,
                "send_message", ALLOWED_GUILD);

        assertThatThrownBy(() -> policy.apply(ToolCallbackProvider.from(callback(
                "send_message",
                schemaWithTypes("channelId", "integer", "message", "string"),
                new AtomicReference<>()))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Discord target arguments must use JSON string schemas")
                .hasMessageContaining("channelId");
    }

    @Test
    void scopedStartupWarnsForMissingGuildsAndSummarizesExports() {
        JDA jda = mock(JDA.class);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        PrintStream original = System.err;
        try {
            System.setErr(new PrintStream(output, true, StandardCharsets.UTF_8));
            ToolCallbackProvider scoped = policy(jda, ALLOWED_GUILD,
                    "get_server_info", ALLOWED_GUILD).apply(ToolCallbackProvider.from(
                            callback("get_server_info", schema("guildId"),
                                    new AtomicReference<>())));

            assertThat(scoped.getToolCallbacks()).hasSize(1);
        } finally {
            System.setErr(original);
        }

        assertThat(output.toString(StandardCharsets.UTF_8))
                .contains("WARNING: Discord allowed guilds not currently visible to the bot: ["
                        + ALLOWED_GUILD + "]")
                .contains("Discord guild scope exported tools: [get_server_info]");
    }

    @Test
    void channelArgumentClassifierIgnoresUnrelatedObjectIds() {
        assertThat(McpAccessPolicy.isGuildChannelArgument("channelId")).isTrue();
        assertThat(McpAccessPolicy.isGuildChannelArgument("parentCategoryId")).isTrue();
        assertThat(McpAccessPolicy.isGuildChannelArgument("forumPostId")).isTrue();
        assertThat(McpAccessPolicy.isGuildChannelArgument("messageId")).isFalse();
        assertThat(McpAccessPolicy.isGuildChannelArgument("userId")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"send_message", "edit_message"})
    void rawMessageReferencesCannotReadFromOutsideTheAllowedGuild(String toolName) {
        JDA jda = mock(JDA.class);
        stubChannel(jda, CHANNEL, ALLOWED_GUILD);
        stubChannel(jda, OTHER_CHANNEL, DENIED_GUILD);
        AtomicReference<String> forwarded = new AtomicReference<>();
        ToolCallback tool = policy(jda, ALLOWED_GUILD, toolName, "")
                .apply(ToolCallbackProvider.from(callback(toolName,
                        schema("channelId", "payloadJson", "filesJson"), forwarded))).getToolCallbacks()[0];
        ObjectMapper json = new ObjectMapper();
        String reference = """
                {"message_reference":{"type":1,"message_id":"987654321098765432","channel_id":"%s"}}
                """;
        String denied = json.writeValueAsString(Map.of("channelId", CHANNEL,
                "payloadJson", reference.formatted(OTHER_CHANNEL)));
        assertThatThrownBy(() -> tool.call(denied)).isInstanceOf(SecurityException.class);
        String deniedGuild = json.writeValueAsString(Map.of("channelId", CHANNEL, "payloadJson", """
                {"message_reference":{"guild_id":"%s","message_id":"987654321098765432"}}
                """.formatted(DENIED_GUILD)));
        assertThatThrownBy(() -> tool.call(deniedGuild)).isInstanceOf(SecurityException.class);
        assertThat(forwarded.get()).isNull();

        String allowed = json.writeValueAsString(Map.of("channelId", CHANNEL,
                "payloadJson", reference.formatted(CHANNEL)));
        tool.call(allowed);
        assertThat(forwarded.get()).isEqualTo(allowed);
    }

    @ParameterizedTest
    @ValueSource(strings = {ALLOWED_GUILD, DENIED_GUILD, "standard", "missing"})
    @SuppressWarnings("unchecked")
    void stickerReferencesRespectGuildScope(String source) {
        JDA jda = mock(JDA.class);
        stubChannel(jda, CHANNEL, ALLOWED_GUILD);
        StickerUnion sticker = mock(StickerUnion.class);
        boolean standard = source.equals("standard");
        when(sticker.getType()).thenReturn(standard ? Sticker.Type.STANDARD : Sticker.Type.GUILD);
        if (!standard) {
            GuildSticker custom = mock(GuildSticker.class);
            when(sticker.asGuildSticker()).thenReturn(custom);
            when(custom.getGuildId()).thenReturn(source);
        }
        RestAction<StickerUnion> retrieve = mock(RestAction.class);
        when(jda.retrieveSticker(any(StickerSnowflake.class))).thenReturn(retrieve);
        boolean missing = source.equals("missing");
        if (missing) {
            var unavailable = mock(ErrorResponseException.class);
            when(retrieve.complete()).thenThrow(unavailable);
        } else {
            when(retrieve.complete()).thenReturn(sticker);
        }
        AtomicReference<String> forwarded = new AtomicReference<>();
        ToolCallback tool = only(policy(jda, ALLOWED_GUILD, "send_message", "").apply(
                ToolCallbackProvider.from(callback("send_message", schema("channelId", "payloadJson"), forwarded))));
        String args = new ObjectMapper().writeValueAsString(Map.of("channelId", CHANNEL,
                "payloadJson", "{\"sticker_ids\":[\"987654321098765432\"]}"));
        if (missing || source.equals(DENIED_GUILD)) {
            assertThatThrownBy(() -> tool.call(args)).isInstanceOf(SecurityException.class)
                    .hasMessageContaining("outside the allowed guild scope");
            assertThat(forwarded.get()).isNull();
        } else {
            tool.call(args);
            assertThat(forwarded.get()).isSameAs(args);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"send_message", "edit_message"})
    void messagePayloadBudgetAppliesOnlyToPayloadFields(String toolName) {
        JDA jda = mock(JDA.class);
        stubChannel(jda, CHANNEL, ALLOWED_GUILD);
        AtomicReference<String> received = new AtomicReference<>();
        var provider = ToolCallbackProvider.from(callback(toolName,
                schema("channelId", "payloadJson", "filesJson",
                        "send_message".equals(toolName) ? "message" : "newMessage"), received));
        var arguments = new ObjectMapper();
        String payload = "{\"content\":\"" + "a".repeat(20_000) + "\"}";
        String call = arguments.writeValueAsString(Map.of("channelId", CHANNEL, "payloadJson", payload));
        ToolCallback tool = only(policy(jda, ALLOWED_GUILD, toolName, "").apply(provider));
        tool.call(call);
        assertThat(received.get()).isEqualTo(call);
        String textArgument = "send_message".equals(toolName) ? "message" : "newMessage";
        assertThatThrownBy(() -> tool.call(arguments.writeValueAsString(Map.of("channelId", CHANNEL,
                textArgument, "a".repeat(20_000))))).hasMessageContaining("maximum supported size");
        assertThatThrownBy(() -> tool.call(arguments.writeValueAsString(Map.of("channelId", CHANNEL,
                "payloadJson", " ".repeat(McpAccessPolicy.MAX_MESSAGE_PAYLOAD_CHARACTERS + 1)))))
                .hasMessageContaining("payloadJson exceeds the maximum supported size");
    }

    @Test
    void richMessagePolicyAccountsForBothLargeArgumentsInTheDocumentBudget() {
        JDA jda = mock(JDA.class);
        stubChannel(jda, CHANNEL, ALLOWED_GUILD);
        AtomicReference<String> received = new AtomicReference<>();
        ObjectMapper json = new ObjectMapper();
        ToolCallback tool = only(policy(jda, ALLOWED_GUILD, "send_message", "")
                .apply(ToolCallbackProvider.from(callback("send_message",
                        schema("channelId", "payloadJson", "filesJson"), received))));
        // Together these cross the file argument cap plus the ordinary document overhead.
        String call = json.writeValueAsString(Map.of("channelId", CHANNEL,
                "payloadJson", "{}" + " ".repeat(150_000),
                "filesJson", "[]" + " ".repeat(McpAccessPolicy.MAX_MESSAGE_FILES_JSON_CHARACTERS - 2)));
        tool.call(call);
        assertThat(received.get()).isSameAs(call);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ALLOWED_GUILD})
    void startupExplainsInlineUploadsWhenSendFileIsUnavailable(String guilds) {
        ToolCallback send = callback("send_message",
                schema("channelId", "message", "payloadJson", "filesJson"), new AtomicReference<>());
        PrintStream original = System.err;
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try {
            System.setErr(new PrintStream(output, true, StandardCharsets.UTF_8));
            policy(mock(JDA.class), guilds, "send_message", "").apply(ToolCallbackProvider.from(send));
        } finally {
            System.setErr(original);
        }
        assertThat(output.toString(StandardCharsets.UTF_8)).contains("Discord message tools include bounded inline uploads.");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ALLOWED_GUILD})
    void messageSchemasAdvertiseRichArgumentsAndOnlyOfferGrantedCrosspost(String guilds) {
        JDA jda = mock(JDA.class);
        stubChannel(jda, CHANNEL, ALLOWED_GUILD);
        ObjectMapper json = new ObjectMapper();
        AtomicReference<String> forwarded = new AtomicReference<>();
        var provider = ToolCallbackProvider.from(
                callback("send_message", schema("channelId", "message", "payloadJson", "filesJson", "crosspost"),
                        forwarded),
                callback("publish_message", schema("channelId", "messageId"), new AtomicReference<>()));
        ToolCallback send = only(policy(jda, guilds, "send_message", "").apply(provider));
        var schemaWithoutCrosspost = json.readTree(send.getToolDefinition().inputSchema());
        assertThat(schemaWithoutCrosspost.get("properties").propertyNames())
                .containsExactlyInAnyOrder("channelId", "message", "payloadJson", "filesJson");
        String payloadCall = json.writeValueAsString(Map.of("channelId", CHANNEL, "payloadJson", "{}"));
        send.call(payloadCall);
        assertThat(forwarded.get()).isSameAs(payloadCall);
        String textCall = json.writeValueAsString(Map.of("channelId", CHANNEL, "message", "hello", "payloadJson", ""));
        send.call(textCall);
        assertThat(forwarded.get()).isSameAs(textCall);

        var enabled = policy(jda, guilds, "send_message,publish_message", "").apply(provider);
        var richSchema = json.readTree(enabled.getToolCallbacks()[0].getToolDefinition().inputSchema());
        assertThat(richSchema.get("properties").propertyNames())
                .containsExactlyInAnyOrder("channelId", "message", "payloadJson", "filesJson", "crosspost");
    }

    @Test
    void newWritesRequireIndividualGrantsAndRejectCrossGuildTargets() {
        JDA jda = mock(JDA.class);
        stubChannel(jda, CHANNEL, ALLOWED_GUILD);
        stubChannel(jda, OTHER_CHANNEL, DENIED_GUILD);
        AtomicInteger called = new AtomicInteger();
        String schema = "{\"type\":\"object\",\"properties\":{\"channelId\":{\"type\":\"string\"},"
                + "\"messageId\":{\"type\":\"string\"},\"pinned\":{\"type\":\"boolean\"}},\"required\":[\"channelId\",\"messageId\",\"pinned\"]}";
        ToolCallbackProvider provider = ToolCallbackProvider.from(countingCallback("set_message_pin", schema, called));
        assertThat(policy(jda, ALLOWED_GUILD, "", "").apply(provider).getToolCallbacks()).isEmpty();

        ToolCallback pin = only(policy(jda, ALLOWED_GUILD, "set_message_pin", "").apply(provider));
        String args = "{\"channelId\":\"%s\",\"messageId\":\"345678901234567890\",\"pinned\":true}";
        assertThatThrownBy(() -> pin.call(args.formatted(OTHER_CHANNEL)))
                .hasMessageContaining("outside the allowed guild scope");
        assertThat(called.get()).isZero();
        assertThat(pin.call(args.formatted(CHANNEL))).isEqualTo("called");
        assertThat(called.get()).isEqualTo(1);
    }

    @Test
    void realToolSurfaceRequiresExplicitGuildScopeReview() {
        ToolCallbackProvider realTools = realToolProvider();
        assertThat(McpAccessPolicy.reviewedToolNames())
                .isEqualTo(Arrays.stream(realTools.getToolCallbacks())
                        .map(callback -> callback.getToolDefinition().name())
                        .collect(Collectors.toSet()));
        ToolCallbackProvider scoped = policy(mock(JDA.class), ALLOWED_GUILD, "", "")
                .apply(realTools);
        var sendDefinition = Arrays.stream(scoped.getToolCallbacks()).map(ToolCallback::getToolDefinition)
                .filter(definition -> definition.name().equals("send_message")).findFirst().orElseThrow();
        assertThat(sendDefinition.description()).doesNotContain("crosspost", "publish_message");
        assertThat(sendDefinition.inputSchema()).doesNotContain("\"crosspost\"");
        assertThat(Arrays.stream(scoped.getToolCallbacks())
                .map(callback -> callback.getToolDefinition().name()).sorted().toList())
                .containsExactly(
                        "add_reaction", "assign_role", "ban_member", "cancel_guild_scheduled_event_occurrence",
                        "create_category", "create_emoji", "create_forum_channel", "create_forum_post",
                        "create_guild_scheduled_event", "create_role", "create_stage_channel", "create_text_channel",
                        "create_voice_channel", "delete_category", "delete_channel", "delete_channel_permission_overwrite",
                        "delete_emoji", "delete_guild_scheduled_event", "delete_message", "delete_role",
                        "disconnect_member", "edit_category", "edit_emoji", "edit_forum_channel",
                        "edit_guild_scheduled_event", "edit_message", "edit_role", "edit_text_channel",
                        "edit_voice_channel", "find_category", "find_channel", "get_attachment",
                        "get_automod_rule", "get_bans", "get_bot_info", "get_channel_info",
                        "get_channel_permissions", "get_channel_webhook", "get_emoji_details", "get_forum_channel_info",
                        "get_guild_application_command", "get_guild_onboarding", "get_guild_scheduled_event_users", "get_guild_soundboard_sound",
                        "get_guild_sticker", "get_guild_welcome_screen", "get_member_by_id", "get_message",
                        "get_message_poll", "get_message_replies", "get_server_info", "get_stage_instance",
                        "get_thread_info", "get_user_id_by_name", "kick_member", "list_active_threads",
                        "list_automod_rules", "list_channel_permission_overwrites", "list_channels", "list_channels_in_category",
                        "list_default_soundboard_sounds", "list_emojis", "list_forum_channels", "list_forum_posts",
                        "list_forum_tags", "list_guild_application_commands", "list_guild_integrations", "list_guild_scheduled_event_occurrence_users",
                        "list_guild_scheduled_events", "list_guild_soundboard_sounds", "list_guild_stickers", "list_message_reaction_users",
                        "list_pinned_messages", "list_poll_voters", "list_roles", "list_thread_members",
                        "list_threads", "modify_forum_post", "modify_voice_state", "move_channel",
                        "move_member", "read_messages", "remove_reaction", "remove_role",
                        "remove_timeout", "search_members", "search_messages", "send_message",
                        "set_nickname", "timeout_member", "unban_member", "upsert_member_channel_permissions",
                        "upsert_role_channel_permissions");
    }

    @Test
    void everyGuildResolvableToolWithAnExplicitGrantExportsItsRealSchema() {
        var provider = realToolProvider();
        var mapper = new ObjectMapper();
        var guildTools = Arrays.stream(provider.getToolCallbacks())
                .map(ToolCallback::getToolDefinition)
                .filter(tool -> mapper.readTree(tool.inputSchema()).path("properties").propertyNames().stream()
                        .anyMatch(name -> "guildId".equals(name) || McpAccessPolicy.isGuildChannelArgument(name)))
                .map(ToolDefinition::name).toList();

        var exported = policy(mock(JDA.class), ALLOWED_GUILD, String.join(",", guildTools), "")
                .apply(provider).getToolCallbacks();

        assertThat(Arrays.stream(exported).map(callback -> callback.getToolDefinition().name()).toList())
                .containsExactlyInAnyOrderElementsOf(guildTools);
    }

    @Test
    void consolidationPreservesShippedToolsAndTheirExplicitGrants() {
        var provider = realToolProvider();
        var aliases = Set.of("find_channel", "find_category", "list_channels_in_category", "list_forum_channels",
                "get_forum_channel_info", "list_forum_tags");
        var defaultNames = Arrays.stream(policy(mock(JDA.class), "", "", "").apply(provider).getToolCallbacks())
                .map(callback -> callback.getToolDefinition().name()).toList();
        assertThat(defaultNames).containsAll(aliases)
                .contains("list_channels", "get_channel_info", "get_channel_permissions",
                        "list_guild_scheduled_events", "set_message_pin");
        assertThat(defaultNames).hasSize(provider.getToolCallbacks().length);
        assertThat(Arrays.stream(provider.getToolCallbacks()).map(c -> c.getToolDefinition().name()).toList())
                .doesNotContain("get_channel_member_permissions", "get_channel_role_permissions",
                        "get_guild_scheduled_event", "pin_message", "unpin_message");

        var explicit = policy(mock(JDA.class), ALLOWED_GUILD, String.join(",", aliases), "").apply(provider);
        assertThat(Arrays.stream(explicit.getToolCallbacks()).map(c -> c.getToolDefinition().name()).toList())
                .containsExactlyInAnyOrderElementsOf(aliases);
        var updatedPin = policy(mock(JDA.class), ALLOWED_GUILD, "set_message_pin", "").apply(provider);
        assertThat(only(updatedPin).getToolDefinition().name()).isEqualTo("set_message_pin");
    }

    private static ToolCallbackProvider realToolProvider() {
        return MethodToolCallbackProvider.builder().toolObjects(
                mock(DiscordService.class), mock(MessageService.class), mock(UserService.class),
                mock(ChannelService.class), mock(CategoryService.class), mock(WebhookService.class),
                mock(ThreadService.class), mock(RoleService.class), mock(ModerationService.class),
                mock(VoiceChannelService.class), mock(ScheduledEventService.class),
                mock(InviteService.class), mock(ChannelPermissionService.class),
                mock(EmojiService.class), mock(ForumService.class), mock(GuildOperationsService.class),
                mock(ApplicationCommandService.class)).build();
    }

    private static McpAccessPolicy policy(JDA jda, String guilds, String tools,
                                          String defaultGuild) {
        return new McpAccessPolicy(jda, new ObjectMapper(), guilds, tools, defaultGuild);
    }

    private static void stubChannel(JDA jda, String channelId, String guildId) {
        GuildChannel channel = mock(GuildChannel.class);
        Guild guild = mock(Guild.class);
        when(jda.getGuildChannelById(channelId)).thenReturn(channel);
        when(channel.getGuild()).thenReturn(guild);
        when(guild.getId()).thenReturn(guildId);
    }

    private static ToolCallback only(ToolCallbackProvider provider) {
        assertThat(provider.getToolCallbacks()).hasSize(1);
        return provider.getToolCallbacks()[0];
    }

    private static ToolCallback countingCallback(String name, String schema, AtomicInteger calls) {
        return new ToolCallback() {
            private final ToolDefinition definition = ToolDefinition.builder()
                    .name(name).description("test").inputSchema(schema).build();

            @Override
            public ToolDefinition getToolDefinition() {
                return definition;
            }

            @Override
            public String call(String arguments) {
                calls.incrementAndGet();
                return "called";
            }
        };
    }

    private static ToolCallback callback(String name, String schema,
                                         AtomicReference<String> received) {
        return new ToolCallback() {
            private final ToolDefinition definition = ToolDefinition.builder()
                    .name(name).description("test").inputSchema(schema).build();

            @Override
            public ToolDefinition getToolDefinition() {
                return definition;
            }

            @Override
            public String call(String arguments) {
                received.set(arguments);
                return "called";
            }
        };
    }

    private static String schema(String... properties) {
        String body = Arrays.stream(properties)
                .map(name -> "\"" + name + "\":{\"type\":\"string\"}")
                .collect(Collectors.joining(","));
        return "{\"type\":\"object\",\"properties\":{" + body + "}}";
    }

    private static String structuredSchema(String name, String type) {
        return "{\"type\":\"object\",\"properties\":{"
                + "\"guildId\":{\"type\":\"string\"},"
                + "\"" + name + "\":{\"type\":\"" + type + "\"}}}";
    }

    private static String schemaWithTypes(String... namesAndTypes) {
        StringBuilder body = new StringBuilder();
        for (int index = 0; index < namesAndTypes.length; index += 2) {
            if (body.length() > 0) {
                body.append(',');
            }
            body.append('"').append(namesAndTypes[index]).append("\":{\"type\":\"")
                    .append(namesAndTypes[index + 1]).append("\"}");
        }
        return "{\"type\":\"object\",\"properties\":{" + body + "}}";
    }
}
