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
            assertThat(transport.requests).hasSize(1);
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
            assertThat(transport.requests).hasSize(1);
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
                    {"prompts":[{"options":[{"channel_ids":["%s"]}]}]}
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
            assertThat(transport.requests).hasSize(1);
        }
    }
}
