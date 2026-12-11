package dev.saseq.services;

import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.SelfUser;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.utils.data.DataObject;
import okhttp3.Request;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Timeout(15)
class DiscordParityToolsTest {
    private static final String GUILD = "123456789012345678";
    private static final String OTHER_GUILD = "223456789012345678";
    private static final String TARGET = "323456789012345678";
    private static final String APP = "423456789012345678";

    @Test
    void channelDiscoveryCombinesCategoryTypeAndExactNameFilters() {
        var jda = mock(net.dv8tion.jda.api.JDA.class);
        var guild = mock(Guild.class);
        var category = mock(net.dv8tion.jda.api.entities.channel.concrete.Category.class);
        var first = mock(net.dv8tion.jda.api.entities.channel.middleman.GuildChannel.class);
        var second = mock(net.dv8tion.jda.api.entities.channel.middleman.GuildChannel.class);
        var elsewhere = mock(net.dv8tion.jda.api.entities.channel.middleman.GuildChannel.class);
        var forum = mock(net.dv8tion.jda.api.entities.channel.middleman.GuildChannel.class);
        var type = net.dv8tion.jda.api.entities.channel.ChannelType.TEXT;
        when(jda.getGuildById(GUILD)).thenReturn(guild);
        when(guild.getChannels()).thenReturn(java.util.List.of(category, first, second, forum, elsewhere));
        when(guild.getCategoryById(TARGET)).thenReturn(category);
        when(category.getChannels()).thenReturn(java.util.List.of(first, second, forum));
        for (var channel : java.util.List.of(first, second, forum, elsewhere)) {
            when(channel.getName()).thenReturn("planning");
        }
        when(first.getType()).thenReturn(type);
        when(second.getType()).thenReturn(type);
        when(elsewhere.getType()).thenReturn(type);
        when(forum.getType()).thenReturn(net.dv8tion.jda.api.entities.channel.ChannelType.FORUM);
        when(first.getId()).thenReturn("123456789123456789");
        when(second.getId()).thenReturn("223456789123456789");
        when(forum.getId()).thenReturn("323456789123456789");
        when(elsewhere.getId()).thenReturn("423456789123456789");

        var service = new ChannelService(jda);
        assertThat(service.listChannels(GUILD, "PLANNING", "text", TARGET))
                .contains("Retrieved 2 channels", first.getId(), second.getId())
                .doesNotContain(forum.getId(), elsewhere.getId());
        assertThat(service.listChannels(GUILD, "plan", null, TARGET)).contains("No channels match");
        assertThatThrownBy(() -> service.listChannels(GUILD, null, null, OTHER_GUILD))
                .hasMessageContaining("Category not found in this server");
    }

    @Test
    void channelDetailsIncludeForumSettingsAndTags() {
        var jda = mock(net.dv8tion.jda.api.JDA.class);
        var guild = mock(Guild.class);
        var forum = mock(net.dv8tion.jda.api.entities.channel.concrete.ForumChannel.class);
        var tag = mock(net.dv8tion.jda.api.entities.channel.forums.ForumTag.class);
        when(jda.getGuildById(GUILD)).thenReturn(guild);
        doReturn(forum).when(guild).getGuildChannelById(TARGET);
        when(forum.getType()).thenReturn(net.dv8tion.jda.api.entities.channel.ChannelType.FORUM);
        when(forum.getName()).thenReturn("planning");
        when(forum.getId()).thenReturn(TARGET);
        when(forum.getDefaultSortOrder()).thenReturn(
                net.dv8tion.jda.api.entities.channel.attribute.IPostContainer.SortOrder.values()[0]);
        when(forum.getDefaultLayout()).thenReturn(
                net.dv8tion.jda.api.entities.channel.concrete.ForumChannel.Layout.LIST_VIEW);
        when(forum.getTimeCreated()).thenReturn(java.time.OffsetDateTime.parse("2026-12-01T02:00:00Z"));
        when(forum.getAvailableTags()).thenReturn(java.util.List.of(tag));
        when(tag.getId()).thenReturn(APP);
        when(tag.getName()).thenReturn("planned");
        when(tag.isModerated()).thenReturn(true);

        assertThat(new ChannelService(jda).getChannelInfo(GUILD, TARGET))
                .contains("Type: FORUM", "Default Layout: LIST_VIEW", "planned (ID: " + APP + ") [moderated]");
    }

    @Test
    void settingAMessagePinRequiresAStateAndUsesTheCorrespondingOperation() {
        var jda = mock(net.dv8tion.jda.api.JDA.class);
        var channel = mock(net.dv8tion.jda.api.entities.channel.concrete.TextChannel.class);
        var pin = mock(net.dv8tion.jda.api.requests.restaction.AuditableRestAction.class);
        var unpin = mock(net.dv8tion.jda.api.requests.restaction.AuditableRestAction.class);
        when(jda.getTextChannelById(TARGET)).thenReturn(channel);
        doReturn(pin).when(channel).pinMessageById(APP);
        doReturn(unpin).when(channel).unpinMessageById(APP);
        var service = new MessageService(jda, mock(dev.saseq.configs.McpAccessPolicy.class));

        assertThatThrownBy(() -> service.setMessagePin(TARGET, APP, null)).hasMessageContaining("pinned");
        org.mockito.Mockito.verifyNoInteractions(pin, unpin);
        assertThat(service.setMessagePin(TARGET, APP, true)).contains("Pinned message");
        assertThat(service.setMessagePin(TARGET, APP, false)).contains("Unpinned message");
        org.mockito.Mockito.verify(pin).complete();
        org.mockito.Mockito.verify(unpin).complete();
    }

    @Test
    void pinPageUsesTheCurrentEndpointAndReturnsOnlyPinMetadata() {
        try (var transport = new OccurrenceTransport()) {
            var service = new MessageService(transport.jda, mock(dev.saseq.configs.McpAccessPolicy.class));
            String pinned = "2026-12-01T02:00:00Z";
            transport.replies.add("""
                    {"items":[{"pinned_at":"%s","message":{"id":"%s","content":"private content"}}],"has_more":true}
                    """.formatted(pinned, TARGET));
            String result = service.listPinnedMessages(GUILD, 25, pinned);
            assertThat(result).contains(TARGET, "pinnedAt", "hasMore").doesNotContain("private content");
            Request request = transport.requests.get(0);
            assertThat(request.url().encodedPath()).endsWith("/channels/" + GUILD + "/messages/pins");
            assertThat(request.url().queryParameter("before")).isEqualTo(pinned);
            assertThat(request.url().queryParameter("limit")).isEqualTo("25");
            assertThatThrownBy(() -> service.listPinnedMessages(GUILD, 51, null))
                    .hasMessageContaining("50 pins");
            assertThatThrownBy(() -> service.listPinnedMessages(GUILD, 50, "not-a-timestamp"))
                    .hasMessageContaining("ISO 8601 pin timestamp");
            transport.replies.add("{\"items\":[],\"has_more\":false}");
            service.listPinnedMessages(GUILD, 50, " ");
            assertThat(transport.requests.get(1).url().queryParameter("before")).isNull();
            transport.replies.add("{\"items\":[{\"pinned_at\":\"2026-12-01T02:00:00Z\"}],\"has_more\":false}");
            assertThatThrownBy(() -> service.listPinnedMessages(GUILD, 25, null))
                    .hasMessageContaining("unreadable pin listing");
        }
    }

    @Test
    void memberPageUsesBoundedCursorAndReturnsDiscordJson() {
        try (var transport = new OccurrenceTransport()) {
            var service = new GuildOperationsService(transport.jda, GUILD);
            transport.replies.add("[{\"user\":{\"id\":\"" + TARGET + "\"}}]");
            assertThat(service.listGuildMembers(null, 2, TARGET)).contains(TARGET);
            Request request = transport.requests.get(0);
            assertThat(request.url().encodedPath()).endsWith("/guilds/" + GUILD + "/members");
            assertThat(request.url().queryParameter("limit")).isEqualTo("2");
            assertThat(request.url().queryParameter("after")).isEqualTo(TARGET);

            assertThatThrownBy(() -> service.listGuildMembers(null, 101, null))
                    .hasMessageContaining("between 1 and 100");
            assertThatThrownBy(() -> service.listGuildMembers(null, 2, "../@me"))
                    .hasMessageContaining("snowflake");
            transport.replies.add("[]");
            service.listGuildMembers(null, 2, "");
            assertThat(transport.requests.get(1).url().queryParameter("after")).isNull();
            assertThat(transport.requests).hasSize(2);
        }
    }

    @Test
    void guildOperationsRejectNestedChannelReferencesToAnotherGuild() {
        try (var transport = new OccurrenceTransport()) {
            var service = new GuildOperationsService(transport.jda, GUILD);
            var channel = mock(GuildChannel.class);
            var guild = mock(Guild.class);
            when(channel.getGuild()).thenReturn(guild);
            when(guild.getId()).thenReturn(OTHER_GUILD);
            doReturn(channel).when(transport.jda).getGuildChannelById(TARGET);

            assertThatThrownBy(() -> service.editGuildOnboarding(null, """
                    {"prompts":[{"options":[{"channel_ids":["%s"]}]}],
                     "default_channel_ids":[],"enabled":true,"mode":0}
                    """.formatted(TARGET))).hasMessageContaining("another server");
            assertThatThrownBy(() -> service.createAutomodRule(null, """
                    {"actions":[{"type":2,"metadata":{"channel_id":"%s"}}]}
                    """.formatted(TARGET))).hasMessageContaining("another server");
            assertThatThrownBy(() -> service.editGuildWelcomeScreen(null, """
                    {"welcome_channels":[{"channel_id":"%s"}]}
                    """.formatted(TARGET))).hasMessageContaining("another server");
            assertThat(transport.requests).isEmpty();
        }
    }

    @Test
    void onboardingTogglePreservesAConfigurationLargerThanTheOrdinaryArgumentLimit() {
        try (var transport = new OccurrenceTransport()) {
            var service = new GuildOperationsService(transport.jda, GUILD);
            assertThatThrownBy(() -> service.editGuildOnboarding(null, "{\"mode\":null}"))
                    .hasMessageContaining("Invalid onboarding mode");
            assertThat(transport.requests).isEmpty();

            var options = net.dv8tion.jda.api.utils.data.DataArray.empty();
            for (int i = 0; i < 50; i++) {
                options.add(DataObject.empty().put("id", TARGET).put("title", "Option " + i)
                        .put("description", "a".repeat(350)));
            }
            var prompts = net.dv8tion.jda.api.utils.data.DataArray.empty()
                    .add(DataObject.empty().put("id", TARGET).put("title", "Test").put("options", options));
            var current = DataObject.empty().put("guild_id", GUILD).put("enabled", false).put("mode", 0)
                    .put("prompts", prompts).put("default_channel_ids", java.util.List.of(TARGET));
            assertThat(current.toString().length()).isGreaterThan(16_384);
            transport.replies.add(current.toString());
            transport.replies.add("{}");
            service.editGuildOnboarding(null, "{\"enabled\":true}");

            assertThat(transport.requests).extracting(Request::method).containsExactly("GET", "PUT");
            assertThat(transport.requests.get(1).url().encodedPath()).endsWith("/guilds/" + GUILD + "/onboarding");
            var sent = DataObject.fromJson(transport.bodies.get(1));
            assertThat(sent.keys()).containsExactlyInAnyOrder("enabled", "mode", "prompts", "default_channel_ids");
            assertThat(sent.getBoolean("enabled")).isTrue();
            assertThat(sent.getInt("mode")).isZero();
            assertThat(sent.getArray("default_channel_ids").getString(0)).isEqualTo(TARGET);
            assertThat(sent.getArray("prompts").toList()).isEqualTo(prompts.toList());
        }
    }

    @Test
    void onboardingPreservesCustomAndUnicodeOptionEmojiInTheRequestShape() {
        try (var transport = new OccurrenceTransport()) {
            var service = new GuildOperationsService(transport.jda, GUILD);
            transport.replies.add("""
                    {"enabled":false,"mode":0,"default_channel_ids":[],
                     "prompts":[{"id":"%s","title":"Colors","options":[
                       {"id":"%s","title":"Custom","emoji":{"id":"%s","name":"glow","animated":true},
                        "role_ids":["%s"]},
                       {"id":"%s","title":"Unicode","emoji":{"id":null,"name":"\u2728"}}
                     ]}]}
                    """.formatted(TARGET, TARGET, APP, OTHER_GUILD, APP));
            transport.replies.add("{}");
            service.editGuildOnboarding(null, "{\"enabled\":true}");

            var body = DataObject.fromJson(transport.bodies.get(1));
            var prompt = body.getArray("prompts").getObject(0);
            var custom = prompt.getArray("options").getObject(0);
            var unicode = prompt.getArray("options").getObject(1);
            assertThat(custom.keys()).doesNotContain("emoji");
            assertThat(custom.getString("emoji_id")).isEqualTo(APP);
            assertThat(custom.getString("emoji_name")).isEqualTo("glow");
            assertThat(custom.getBoolean("emoji_animated")).isTrue();
            assertThat(custom.getArray("role_ids").getString(0)).isEqualTo(OTHER_GUILD);
            assertThat(unicode.getString("emoji_id", null)).isNull();
            assertThat(unicode.getString("emoji_name")).isEqualTo("\u2728");
            assertThat(unicode.keys()).doesNotContain("emoji");
        }
    }

    @Test
    void onboardingRefusesToDropAnUnknownOptionFieldDuringReplacement() {
        try (var transport = new OccurrenceTransport()) {
            var service = new GuildOperationsService(transport.jda, GUILD);
            transport.replies.add("""
                    {"enabled":false,"mode":0,"default_channel_ids":[],
                     "prompts":[{"title":"Test","options":[{"title":"Option","new_setting":true}]}]}
                    """);
            assertThatThrownBy(() -> service.editGuildOnboarding(null, "{\"enabled\":true}"))
                    .hasMessageContaining("new_setting")
                    .hasMessageContaining("update was not sent");
            assertThat(transport.requests).extracting(Request::method).containsExactly("GET");
        }
    }

    @Test
    void malformedGuildConfigurationArgumentsFailBeforeMakingRequests() {
        try (var transport = new OccurrenceTransport()) {
            var service = new GuildOperationsService(transport.jda, GUILD);
            assertThatThrownBy(() -> service.editGuildOnboarding(null, "{bad"))
                    .hasMessageContaining("onboardingJson must be a valid JSON object");
            assertThatThrownBy(() -> service.editGuildWelcomeScreen(null, "{\"welcome_channels\":[42]}"))
                    .hasMessageContaining("welcome_channels[0] must be an object");
            assertThatThrownBy(() -> service.editGuildWelcomeScreen(null, "{\"welcome_channels\":[{\"channelId\":\"id\"}]}"))
                    .hasMessageContaining("channel_id string");
            assertThatThrownBy(() -> new ApplicationCommandService(transport.jda, GUILD)
                    .createGuildApplicationCommand(null, "{bad"))
                    .hasMessageContaining("commandJson must be a valid JSON object");
            assertThatThrownBy(() -> service.createAutomodRule(null, "{\"actions\":[{\"metadata\":5}]}"))
                    .hasMessageContaining("AutoMod action metadata must be an object");
            assertThatThrownBy(() -> service.editAutomodRule(null, TARGET, "{\"exempt_channels\":\"id\"}"))
                    .hasMessageContaining("exempt_channels must be an array");
            assertThatThrownBy(() -> service.editAutomodRule(null, TARGET, "{\"exempt_roles\":[123]}"))
                    .hasMessageContaining("exempt_roles[0] must be a Discord snowflake string");
            assertThat(transport.requests).isEmpty();
        }
    }

    @Test
    void onboardingRefusesToWriteWhenCurrentConfigurationIsIncomplete() {
        try (var transport = new OccurrenceTransport()) {
            var service = new GuildOperationsService(transport.jda, GUILD);
            transport.replies.add("{\"enabled\":false,\"mode\":0,\"default_channel_ids\":[]}");
            assertThatThrownBy(() -> service.editGuildOnboarding(null, "{\"enabled\":true}"))
                    .hasMessageContaining("missing prompts");
            assertThat(transport.requests).extracting(Request::method).containsExactly("GET");
        }
    }

    @Test
    void channelPermissionReportsUseEffectiveMemberAndRolePermissions() {
        var jda = mock(net.dv8tion.jda.api.JDA.class);
        var guild = mock(Guild.class);
        var channel = mock(net.dv8tion.jda.api.entities.channel.concrete.TextChannel.class);
        var member = mock(net.dv8tion.jda.api.entities.Member.class);
        var role = mock(net.dv8tion.jda.api.entities.Role.class);
        var retrieveMember = mock(net.dv8tion.jda.api.requests.restaction.CacheRestAction.class);
        when(jda.getGuildById(GUILD)).thenReturn(guild);
        doReturn(channel).when(guild).getGuildChannelById(TARGET);
        when(channel.getId()).thenReturn(TARGET);
        doReturn(retrieveMember).when(guild).retrieveMemberById(APP);
        when(retrieveMember.complete()).thenReturn(member);
        when(guild.getRoleById(OTHER_GUILD)).thenReturn(role);
        when(member.getId()).thenReturn(APP);
        when(role.getId()).thenReturn(OTHER_GUILD);
        var view = net.dv8tion.jda.api.Permission.VIEW_CHANNEL;
        var send = net.dv8tion.jda.api.Permission.MESSAGE_SEND;
        when(member.getPermissions(channel)).thenReturn(java.util.EnumSet.of(view));
        when(role.getPermissions(channel)).thenReturn(java.util.EnumSet.of(view, send));

        var service = new ChannelPermissionService(jda);
        assertThatThrownBy(() -> service.getChannelPermissions(GUILD, TARGET, APP, OTHER_GUILD))
                .hasMessageContaining("exactly one");
        assertThatThrownBy(() -> service.getChannelPermissions(GUILD, TARGET, null, null))
                .hasMessageContaining("exactly one");
        assertThat(service.getChannelPermissions(GUILD, TARGET, APP, null))
                .isEqualTo("Member %s in channel %s: %d (%s)".formatted(APP, TARGET, view.getRawValue(), view.getName()));
        assertThat(service.getChannelPermissions(GUILD, TARGET, null, OTHER_GUILD))
                .startsWith("Role %s in channel %s: %d".formatted(OTHER_GUILD, TARGET, view.getRawValue() | send.getRawValue()))
                .contains(view.getName(), send.getName());
    }

    @Test
    void bulkDeleteRejectsDuplicateEmptyAndUnsafeIdsBeforeCallingDiscord() {
        try (var transport = new OccurrenceTransport()) {
            var service = new MessageService(transport.jda, mock(dev.saseq.configs.McpAccessPolicy.class));
            for (String invalid : java.util.List.of(TARGET + "," + TARGET, TARGET + ",",
                    TARGET + ",../@me", TARGET)) {
                assertThatThrownBy(() -> service.bulkDeleteMessages(GUILD, invalid))
                        .isInstanceOf(IllegalArgumentException.class);
            }
            assertThat(transport.requests).isEmpty();
        }
    }

    @Test
    void uploadsRefuseOversizeInvalidBase64AndUnsafeFilenamesBeforeCallingDiscord() {
        try (var transport = new OccurrenceTransport()) {
            var service = new GuildOperationsService(transport.jda, GUILD);
            assertThatThrownBy(() -> service.createGuildSoundboardSound(null, "Sound", "audio/ogg",
                    "A".repeat(GuildOperationsService.MAX_INLINE_MEDIA_ARGUMENT_CHARACTERS + 1), null))
                    .hasMessageContaining("512 KiB");
            assertThatThrownBy(() -> service.createGuildSticker(null, "Sticker", "", "wave", "a.png", "%%%%"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("base64");
            assertThatThrownBy(() -> service.createGuildSticker(null, "Sticker", "", "wave", "../a.png", "%%%%"))
                    .hasMessageContaining("filename");
            assertThatThrownBy(() -> service.createGuildSoundboardSound(null, "Sound", "audio/ogg", "AAAA", 1.1))
                    .hasMessageContaining("between 0 and 1");
            assertThatThrownBy(() -> service.createGuildSoundboardSound(null, "Sound", "audio/ogg",
                    "data:audio/mpeg;base64,AAAA", null)).hasMessageContaining("must match mediaType");
            assertThatThrownBy(() -> service.createGuildSticker(null, "Sticker", "", "wave",
                    "a.png", "data:image/gif;base64,AAAA")).hasMessageContaining("must match fileName extension");
            assertThat(transport.requests).isEmpty();
        }
    }

    @Test
    void stageAndBuiltInSoundUseTheDestinationChannelAndNativeDiscordPaths() {
        try (var transport = new OccurrenceTransport()) {
            var service = new VoiceChannelService(transport.jda);
            var channel = mock(net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel.class);
            var audio = mock(net.dv8tion.jda.api.entities.channel.unions.AudioChannelUnion.class);
            var guild = mock(Guild.class);
            var member = mock(net.dv8tion.jda.api.entities.SelfMember.class);
            var voiceState = mock(net.dv8tion.jda.api.entities.GuildVoiceState.class);
            doReturn(channel).when(transport.jda).getGuildChannelById(TARGET);
            when(channel.getGuild()).thenReturn(guild);
            when(guild.getSelfMember()).thenReturn(member);
            when(member.getVoiceState()).thenReturn(voiceState);
            assertThatThrownBy(() -> service.sendSoundboardSound(TARGET, "1"))
                    .hasMessageContaining("Connect the bot");
            assertThat(transport.requests).isEmpty();
            when(voiceState.inAudioChannel()).thenReturn(true);
            when(voiceState.getChannel()).thenReturn(audio);
            when(audio.getId()).thenReturn(TARGET);
            when(voiceState.isSuppressed()).thenReturn(true);
            assertThatThrownBy(() -> service.sendSoundboardSound(TARGET, "1"))
                    .hasMessageContaining("able to speak and hear");
            assertThat(transport.requests).isEmpty();
            when(voiceState.isSuppressed()).thenReturn(false);
            transport.replies.add("{}");
            transport.replies.add("{}");
            service.startStageInstance(TARGET, "Test topic");
            service.sendSoundboardSound(TARGET, "1");
            assertThat(transport.requests).extracting(Request::method).containsExactly("POST", "POST");
            assertThat(transport.requests.get(0).url().encodedPath()).endsWith("/stage-instances");
            assertThat(DataObject.fromJson(transport.bodies.get(0)).getString("channel_id")).isEqualTo(TARGET);
            assertThat(transport.requests.get(1).url().encodedPath())
                    .endsWith("/channels/" + TARGET + "/send-soundboard-sound");
            assertThat(DataObject.fromJson(transport.bodies.get(1)).getString("sound_id")).isEqualTo("1");
        }
    }

    @Test
    void webhookLookupAndDeleteRejectAnIdFromAnotherChannel() {
        var jda = mock(net.dv8tion.jda.api.JDA.class);
        var target = mock(net.dv8tion.jda.api.entities.channel.concrete.TextChannel.class);
        var other = mock(net.dv8tion.jda.api.entities.channel.concrete.TextChannel.class);
        var entry = mock(net.dv8tion.jda.api.entities.Webhook.class);
        var targetList = mock(net.dv8tion.jda.api.requests.RestAction.class);
        var otherList = mock(net.dv8tion.jda.api.requests.RestAction.class);
        when(jda.getGuildChannelById(GUILD)).thenReturn(target);
        when(jda.getGuildChannelById(OTHER_GUILD)).thenReturn(other);
        doReturn(targetList).when(target).retrieveWebhooks();
        doReturn(otherList).when(other).retrieveWebhooks();
        when(targetList.complete()).thenReturn(java.util.List.of());
        when(otherList.complete()).thenReturn(java.util.List.of(entry));
        when(entry.getId()).thenReturn(TARGET);
        var service = new WebhookService(jda);

        assertThatThrownBy(() -> service.getChannelWebhook(GUILD, TARGET)).hasMessageContaining("not found in the channel");
        assertThatThrownBy(() -> service.deleteChannelWebhook(GUILD, TARGET)).hasMessageContaining("not found in the channel");
        org.mockito.Mockito.verifyNoInteractions(other);
        org.mockito.Mockito.verifyNoInteractions(entry);
    }

    @Test
    void automodAcceptsThreadsInTheTargetGuild() {
        try (var transport = new OccurrenceTransport()) {
            var service = new GuildOperationsService(transport.jda, GUILD);
            var thread = mock(net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel.class);
            var guild = mock(Guild.class);
            when(guild.getId()).thenReturn(GUILD);
            when(thread.getGuild()).thenReturn(guild);
            doReturn(thread).when(transport.jda).getThreadChannelById(TARGET);
            transport.replies.add("{}");

            service.createAutomodRule(null, """
                    {"name":"Test", "trigger_type":1, "event_type":1, "exempt_channels":["%s"]}
                    """.formatted(TARGET));
            assertThat(transport.requests.get(0).url().encodedPath())
                    .endsWith("/guilds/" + GUILD + "/auto-moderation/rules");
            assertThat(DataObject.fromJson(transport.bodies.get(0)).getArray("exempt_channels").getString(0))
                    .isEqualTo(TARGET);
        }
    }

    @Test
    void threadToolsReportMissingIdentifiersAndArchivedThreadCacheMisses() {
        var jda = mock(net.dv8tion.jda.api.JDA.class);
        var forum = mock(net.dv8tion.jda.api.entities.channel.concrete.ForumChannel.class);
        doReturn(forum).when(jda).getGuildChannelById(TARGET);
        var service = new ThreadService(jda);
        assertThatThrownBy(() -> service.joinThread(""))
                .hasMessageContaining("threadId");
        assertThatThrownBy(() -> service.createThread(null, "Test", false))
                .hasMessageContaining("channelId");
        assertThatThrownBy(() -> service.joinThread(TARGET))
                .hasMessageContaining("list_threads");
        assertThatThrownBy(() -> service.createThread(TARGET, "Test", false))
                .hasMessageContaining("create_forum_post");
    }

    @Test
    void responseLimitSuggestsSmallerPagesOnlyOnPaginatedReads() {
        try (var transport = new OccurrenceTransport()) {
            var service = new GuildOperationsService(transport.jda, GUILD);
            String large = "{\"description\":\"" + "a".repeat(256_000) + "\"}";
            transport.replies.add(large);
            transport.replies.add(large);
            assertThatThrownBy(() -> service.listGuildMembers(null, 25, null))
                    .hasMessageContaining("Request fewer results");
            var truncated = DataObject.fromJson(service.getGuildOnboarding(null));
            assertThat(truncated.getBoolean("truncated")).isTrue();
            assertThat(truncated.getInt("responseCharacters")).isGreaterThan(256_000);
            assertThat(truncated.getString("jsonPrefix")).startsWith("{").hasSize(16_000);
            transport.replies.add(large);
            var write = DataObject.fromJson(service.editGuildWelcomeScreen(null, "{\"enabled\":true}"));
            assertThat(write.getBoolean("writeAccepted")).isTrue();
            assertThat(write.getBoolean("truncated")).isTrue();
        }
    }

    @Test
    void pollReadbackSerializesAnswerIdsTextAndVotes() {
        var jda = mock(net.dv8tion.jda.api.JDA.class);
        var channel = mock(net.dv8tion.jda.api.entities.channel.concrete.TextChannel.class);
        var message = mock(net.dv8tion.jda.api.entities.Message.class);
        var action = mock(net.dv8tion.jda.api.requests.RestAction.class);
        var poll = mock(net.dv8tion.jda.api.entities.messages.MessagePoll.class);
        when(jda.getTextChannelById(GUILD)).thenReturn(channel);
        doReturn(action).when(channel).retrieveMessageById(TARGET);
        when(action.complete()).thenReturn(message);
        when(message.getPoll()).thenReturn(poll);
        var question = new net.dv8tion.jda.api.entities.messages.MessagePoll.Question("Which date?", null);
        var answer = new net.dv8tion.jda.api.entities.messages.MessagePoll.Answer(2L, "Friday", null, 3, false);
        when(poll.getQuestion()).thenReturn(question);
        when(poll.getAnswers()).thenReturn(java.util.List.of(answer));

        var service = new MessageService(jda, mock(dev.saseq.configs.McpAccessPolicy.class));
        var result = DataObject.fromJson(service.getMessagePoll(GUILD, TARGET));
        assertThat(result.getString("question")).isEqualTo("Which date?");
        DataObject first = result.getArray("answers").getObject(0);
        assertThat(first.getLong("id")).isEqualTo(2);
        assertThat(first.getString("text")).isEqualTo("Friday");
        assertThat(first.getInt("votes")).isEqualTo(3);
        assertThatThrownBy(() -> service.clearMessageReactions(GUILD, TARGET, " "))
                .hasMessageContaining("Omit it to clear all reactions");
        org.mockito.Mockito.verify(channel, org.mockito.Mockito.never()).clearReactionsById(TARGET);
    }

    @Test
    void audioDataUriIsAcceptedAndMissingGuildNamesTheArgument() {
        try (var transport = new OccurrenceTransport()) {
            var service = new GuildOperationsService(transport.jda, "");
            assertThatThrownBy(() -> service.listGuildMembers(null, null, null))
                    .hasMessageContaining("guildId");
            assertThat(transport.requests).isEmpty();
            transport.replies.add("{}");
            service.createGuildSoundboardSound(GUILD, "Test sound", "audio/ogg",
                    "data:audio/ogg;base64,AAAA", null);
            assertThat(DataObject.fromJson(transport.bodies.get(0)).getString("sound"))
                    .isEqualTo("data:audio/ogg;base64,AAAA");
        }
    }

    @Test
    void missingPollDistinguishesWithheldContentFromAnAbsentPoll() {
        var jda = mock(net.dv8tion.jda.api.JDA.class);
        var channel = mock(net.dv8tion.jda.api.entities.channel.concrete.TextChannel.class);
        var message = mock(net.dv8tion.jda.api.entities.Message.class);
        var action = mock(net.dv8tion.jda.api.requests.RestAction.class);
        when(jda.getTextChannelById(GUILD)).thenReturn(channel);
        doReturn(action).when(channel).retrieveMessageById(TARGET);
        when(action.complete()).thenReturn(message);
        when(message.getContentRaw()).thenReturn("");
        var intent = net.dv8tion.jda.api.requests.GatewayIntent.MESSAGE_CONTENT;
        when(jda.getGatewayIntents()).thenReturn(java.util.EnumSet.noneOf(intent.getDeclaringClass()));

        var service = new MessageService(jda, mock(dev.saseq.configs.McpAccessPolicy.class));
        assertThatThrownBy(() -> service.getMessagePoll(GUILD, TARGET))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("DISCORD_MCP_ENABLE_MESSAGE_CONTENT");
        when(jda.getGatewayIntents()).thenReturn(java.util.EnumSet.of(intent));
        assertThatThrownBy(() -> service.getMessagePoll(GUILD, TARGET))
                .hasMessage("Message does not contain a poll");
    }

    @Test
    void auditLogPreservesOrdinaryChangesAndRedactsBothInviteFieldsAndWebhookCredentials() {
        try (var transport = new OccurrenceTransport()) {
            var service = new GuildOperationsService(transport.jda, GUILD);
            transport.replies.add("""
                    {"audit_log_entries":[{"id":"%s","changes":[
                      {"key":"code","old_value":"previous-code","new_value":"current-code"},
                      {"key":"vanity_url_code","new_value":"vanity-code"},
                      {"key":"name","new_value":"ordinary rename"}
                    ]}],"webhooks":[{"name":"announcements","token":"webhook-token","url":"webhook-url"}]}
                    """.formatted(TARGET));
            String json = service.listGuildAuditLog(null, 20, null);
            assertThat(json).doesNotContain("previous-code", "current-code", "vanity-code", "webhook-token", "webhook-url");
            var log = DataObject.fromJson(json);
            var changes = log.getArray("audit_log_entries").getObject(0).getArray("changes");
            assertThat(changes.getObject(0).getBoolean("redacted")).isTrue();
            assertThat(changes.getObject(1).getBoolean("redacted")).isTrue();
            assertThat(changes.getObject(2).getString("new_value")).isEqualTo("ordinary rename");
            assertThat(log.getArray("webhooks").getObject(0).getString("name")).isEqualTo("announcements");
        }
    }

    @Test
    void commandWriteUsesAuthenticatedApplicationAndExplicitGuild() {
        try (var transport = new OccurrenceTransport()) {
            var bot = mock(SelfUser.class);
            when(bot.getApplicationId()).thenReturn(APP);
            doReturn(bot).when(transport.jda).getSelfUser();
            var service = new ApplicationCommandService(transport.jda, OTHER_GUILD);
            transport.replies.add("{\"id\":\"" + TARGET + "\"}");
            String result = service.editGuildApplicationCommand(GUILD, TARGET, "{\"description\":\"Updated\"}");

            assertThat(DataObject.fromJson(result).getString("id")).isEqualTo(TARGET);
            Request request = transport.requests.get(0);
            assertThat(request.method()).isEqualTo("PATCH");
            assertThat(request.url().encodedPath())
                    .endsWith("/applications/" + APP + "/guilds/" + GUILD + "/commands/" + TARGET);
            assertThat(DataObject.fromJson(transport.bodies.get(0)).getString("description")).isEqualTo("Updated");
            assertThatThrownBy(() -> service.createGuildApplicationCommand(GUILD, "{\"application_id\":\"10\"}"))
                    .hasMessageContaining("supported command fields");
            assertThatThrownBy(() -> service.getGuildApplicationCommand(GUILD, "invalid"))
                    .hasMessageContaining("command_id must be a Discord snowflake");
            assertThat(transport.requests).hasSize(1);
        }
    }
}
