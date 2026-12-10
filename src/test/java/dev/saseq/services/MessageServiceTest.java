package dev.saseq.services;

import dev.saseq.configs.McpAccessPolicy;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.EmbedType;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.MessageHistory;
import net.dv8tion.jda.api.entities.SelfUser;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.concrete.NewsChannel;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.exceptions.RateLimitedException;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.requests.Response;
import net.dv8tion.jda.api.requests.RestAction;
import net.dv8tion.jda.api.requests.Route;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction;
import net.dv8tion.jda.api.requests.restaction.MessageEditAction;
import net.dv8tion.jda.api.utils.FileUpload;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.internal.requests.RestActionImpl;
import okhttp3.Protocol;
import okhttp3.Request;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.OffsetDateTime;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class MessageServiceTest {

    private static final String CHANNEL_ID = "345678901234567890";
    private static final String MESSAGE_ID = "456789012345678901";
    private static final String JUMP_URL = "https://discord.com/channels/1/345678901234567890/456789012345678901";

    private JDA jda;
    private MessageService messageService;

    @BeforeEach
    void setUp() {
        jda = mock(JDA.class);
        messageService = new MessageService(jda, mock(McpAccessPolicy.class));
    }

    @Test
    void onlyADirectoryMeantToBeReadFromBecomesARoot() throws NoSuchMethodException {
        // LocalFileGuard.resolveWithinRoot confines against a Root, so a directory this service
        // writes to must not be one — otherwise passing the download root there compiles, which is
        // the chained read-and-write configuration the README's security notes argue against,
        // reached by accident.
        //
        // A runtime check inside the caller could not carry this: it compared the root's own name
        // against the literal it had just been built from, three statements above, in the same
        // method. Tautologies read like guards. The compiler does not. Living beside the methods
        // it names, so renaming one fails a test in the file being renamed.
        assertThat(MessageService.class.getDeclaredMethod("allowedDownloadRoot").getReturnType())
                .as("the download root is written to, so it must not be usable as a read root")
                .isEqualTo(Path.class);
        assertThat(MessageService.class.getDeclaredMethod("allowedRoot").getReturnType())
                .as("the upload root is read from by caller-supplied path, so it is a Root")
                .isEqualTo(LocalFileGuard.Root.class);
    }

    @Test
    void readMessagesIncludesStableAuthorIdentityFields() {
        TextChannel channel = mock(TextChannel.class);
        MessageHistory history = mock(MessageHistory.class);
        Message guildMessage = message(
                "111111111111111111",
                "123456789012345678",
                "alice",
                "hello"
        );
        Message directAuthorMessage = message(
                "222222222222222222",
                "234567890123456789",
                "bob",
                "hi"
        );
        RestAction<List<Message>> retrievePast = restAction(List.of(guildMessage, directAuthorMessage));

        when(jda.getTextChannelById("345678901234567890")).thenReturn(channel);
        when(jda.getGatewayIntents()).thenReturn(EnumSet.of(GatewayIntent.MESSAGE_CONTENT));
        when(channel.getHistory()).thenReturn(history);
        when(history.retrievePast(2)).thenReturn(retrievePast);

        String result = messageService.readMessages("345678901234567890", "2", null, null, null);

        assertThat(result).isEqualTo("**Retrieved 2 messages:** \n"
                + "- (ID: 111111111111111111) **[alice]** (Author ID: 123456789012345678) `2026-05-26T00:00Z`: ```hello```\n"
                + "- (ID: 222222222222222222) **[bob]** (Author ID: 234567890123456789) `2026-05-26T00:00Z`: ```hi```");
    }

    @Test
    void readMessagesLabelsWithheldContentInsteadOfRenderingItAsBlank() {
        TextChannel channel = mock(TextChannel.class);
        MessageHistory history = mock(MessageHistory.class);
        Message guildMessage = message(
                "111111111111111111",
                "123456789012345678",
                "alice",
                ""
        );
        RestAction<List<Message>> retrievePast = restAction(List.of(guildMessage));

        when(jda.getTextChannelById(CHANNEL_ID)).thenReturn(channel);
        when(jda.getGatewayIntents()).thenReturn(EnumSet.noneOf(GatewayIntent.class));
        when(channel.getHistory()).thenReturn(history);
        when(history.retrievePast(1)).thenReturn(retrievePast);

        assertThat(messageService.readMessages(CHANNEL_ID, "1", null, null, null))
                .contains("[no text content, or content not available to this bot]")
                .doesNotContain("``````");
    }

    @Test
    void readMessagesPreservesContentDiscordActuallyReturnedWithoutTheIntent() {
        TextChannel channel = mock(TextChannel.class);
        MessageHistory history = mock(MessageHistory.class);
        Message guildMessage = message(
                "111111111111111111",
                "123456789012345678",
                "alice",
                "returned text"
        );
        RestAction<List<Message>> retrievePast = restAction(List.of(guildMessage));

        when(jda.getTextChannelById(CHANNEL_ID)).thenReturn(channel);
        when(jda.getGatewayIntents()).thenReturn(EnumSet.noneOf(GatewayIntent.class));
        when(guildMessage.getContentRaw()).thenReturn("returned text");
        when(channel.getHistory()).thenReturn(history);
        when(history.retrievePast(1)).thenReturn(retrievePast);

        assertThat(messageService.readMessages(CHANNEL_ID, "1", null, null, null))
                .contains("```returned text```")
                .doesNotContain("[no text content, or content not available to this bot]");
    }

    @Test
    void readMessagesUsesRawContentToDetermineAvailability() {
        TextChannel channel = mock(TextChannel.class);
        MessageHistory history = mock(MessageHistory.class);
        Message guildMessage = message(
                "111111111111111111", "123456789012345678", "alice", "raw token");
        when(guildMessage.getContentDisplay()).thenReturn("");
        RestAction<List<Message>> retrievePast = restAction(List.of(guildMessage));

        when(jda.getTextChannelById(CHANNEL_ID)).thenReturn(channel);
        when(jda.getGatewayIntents()).thenReturn(EnumSet.noneOf(GatewayIntent.class));
        when(channel.getHistory()).thenReturn(history);
        when(history.retrievePast(1)).thenReturn(retrievePast);

        assertThat(messageService.readMessages(CHANNEL_ID, "1", null, null, null))
                .contains("```raw token```")
                .doesNotContain("content not available to this bot");
    }

    @Test
    void readMessagesLabelsEmptyTextWhenContentIntentIsEnabled() {
        TextChannel channel = mock(TextChannel.class);
        MessageHistory history = mock(MessageHistory.class);
        Message guildMessage = message(
                "111111111111111111", "123456789012345678", "alice", "");
        RestAction<List<Message>> retrievePast = restAction(List.of(guildMessage));

        when(jda.getTextChannelById(CHANNEL_ID)).thenReturn(channel);
        when(jda.getGatewayIntents()).thenReturn(EnumSet.of(GatewayIntent.MESSAGE_CONTENT));
        when(channel.getHistory()).thenReturn(history);
        when(history.retrievePast(1)).thenReturn(retrievePast);

        assertThat(messageService.readMessages(CHANNEL_ID, "1", null, null, null))
                .contains("[no text content]")
                .doesNotContain("``````");
    }

    @Test
    void readMessagesLabelsBotAuthoredEmptyContentAsExactWithoutIntent() {
        TextChannel channel = mock(TextChannel.class);
        MessageHistory history = mock(MessageHistory.class);
        Message botMessage = message(
                "111111111111111111", "234567890123456789", "BASIC bot", "");
        SelfUser bot = mock(SelfUser.class);
        when(bot.getId()).thenReturn("234567890123456789");
        RestAction<List<Message>> retrievePast = restAction(List.of(botMessage));

        when(jda.getTextChannelById(CHANNEL_ID)).thenReturn(channel);
        when(jda.getSelfUser()).thenReturn(bot);
        when(jda.getGatewayIntents()).thenReturn(EnumSet.noneOf(GatewayIntent.class));
        when(channel.getHistory()).thenReturn(history);
        when(history.retrievePast(1)).thenReturn(retrievePast);

        assertThat(messageService.readMessages(CHANNEL_ID, "1", null, null, null))
                .contains("[no text content]")
                .doesNotContain("not available to this bot");
    }

    @Test
    void sendFileRefusesLocalPathsWhenNoRootIsConfigured(@TempDir Path dir) throws IOException {
        Path file = Files.writeString(dir.resolve("ok.txt"), "hello");
        stubChannel();

        assertThatThrownBy(() -> messageService.sendFile(CHANNEL_ID, file.toString(), null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("DISCORD_MCP_FILE_ROOT");
    }

    @Test
    void sendFileStillReadsARootThatOverlapsTheDownloadRoot(@TempDir Path dir) throws IOException {
        // The deliberate asymmetry, otherwise protected only by prose:
        // set_guild_scheduled_event_image refuses local paths when the upload and download roots
        // overlap, and this tool does not. The chained root was always a widening here, it is
        // documented as one, and taking it away would break deployments that chose it — so the
        // new tool closes the new capability, not the existing one.
        Path shared = Files.createDirectory(dir.resolve("shared"));
        Path file = Files.writeString(shared.resolve("poster.png"), "not really a png");
        messageService.fileRoot = shared.toString();
        messageService.downloadRoot = shared.toString();

        TextChannel channel = stubChannel();
        MessageCreateAction action = mock(MessageCreateAction.class);
        Message sent = mock(Message.class);
        when(channel.sendFiles(any(FileUpload.class))).thenReturn(action);
        when(action.complete()).thenReturn(sent);
        when(sent.getJumpUrl()).thenReturn("https://discord.com/channels/1/2/3");

        assertThat(messageService.sendFile(CHANNEL_ID, file.toString(), null, null, null, null))
                .contains("File sent successfully")
                .doesNotContain("overlap");
    }

    @Test
    void sendFileRefusesAFilesystemRootAsTheAllowedRoot(@TempDir Path dir) throws IOException {
        Path file = Files.writeString(dir.resolve("ok.txt"), "hello");
        messageService.fileRoot = dir.getRoot().toString();
        stubChannel();

        assertThatThrownBy(() -> messageService.sendFile(CHANNEL_ID, file.toString(), null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not be a filesystem root");
    }

    @Test
    void sendFileRefusesTraversalOutOfTheAllowedRoot(@TempDir Path dir) throws IOException {
        Path root = Files.createDirectory(dir.resolve("uploads"));
        Path secret = Files.writeString(dir.resolve("secret.env"), "DISCORD_TOKEN=hunter2");
        messageService.fileRoot = root.toString();
        stubChannel();

        String traversal = root.resolve("..").resolve(secret.getFileName()).toString();
        assertThatThrownBy(() -> messageService.sendFile(CHANNEL_ID, traversal, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not a readable file inside the allowed upload directory");
    }

    @Test
    void sendFileRefusesASymlinkPointingOutOfTheAllowedRoot(@TempDir Path dir) throws IOException {
        Path root = Files.createDirectory(dir.resolve("uploads"));
        Path secret = Files.writeString(dir.resolve("secret.env"), "DISCORD_TOKEN=hunter2");
        Path link = root.resolve("innocent.txt");
        try {
            Files.createSymbolicLink(link, secret);
        } catch (IOException | UnsupportedOperationException e) {
            Assumptions.abort("symlink creation not permitted on this host");
        }
        messageService.fileRoot = root.toString();
        stubChannel();

        // A lexical normalize() would see uploads/innocent.txt and allow this.
        assertThatThrownBy(() -> messageService.sendFile(CHANNEL_ID, link.toString(), null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not a readable file inside the allowed upload directory");
    }

    @Test
    void sendFileUploadsAFileInsideTheAllowedRoot(@TempDir Path dir) throws IOException {
        Path root = Files.createDirectory(dir.resolve("uploads"));
        Path file = Files.writeString(root.resolve("poster.png"), "not really a png");
        messageService.fileRoot = root.toString();

        TextChannel channel = stubChannel();
        MessageCreateAction action = mock(MessageCreateAction.class);
        Message sent = mock(Message.class);
        when(channel.sendFiles(any(FileUpload.class))).thenReturn(action);
        when(action.complete()).thenReturn(sent);
        when(sent.getJumpUrl()).thenReturn("https://discord.com/channels/1/2/3");

        String result = messageService.sendFile(CHANNEL_ID, file.toString(), null, null, null, null);

        assertThat(result).contains("File sent successfully");
    }

    @Test
    void downloadAttachmentRefusesWhenNoDownloadRootIsConfigured() {
        assertThatThrownBy(() -> messageService.downloadAttachment(CHANNEL_ID, "999", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("DISCORD_MCP_DOWNLOAD_ROOT");
    }

    @Test
    void downloadAttachmentDoesNotInheritTheUploadRoot(@TempDir Path dir) throws IOException {
        // Upgrading the jar must not turn an upload directory into a writable one.
        messageService.fileRoot = Files.createDirectory(dir.resolve("uploads")).toString();

        assertThatThrownBy(() -> messageService.downloadAttachment(CHANNEL_ID, "999", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("DISCORD_MCP_DOWNLOAD_ROOT");
    }

    @Test
    void downloadAttachmentChecksTheRootBeforeTouchingTheNetwork() {
        messageService.downloadRoot = "/does/not/exist";

        // No channel stubbed: reaching Discord at all would throw a different error.
        assertThatThrownBy(() -> messageService.downloadAttachment(CHANNEL_ID, "999", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("does not exist or cannot be resolved");
    }

    @Test
    void downloadAttachmentRejectsAnOversizedSetBeforeFetchingAnything(@TempDir Path dir) throws IOException {
        messageService.downloadRoot = Files.createDirectory(dir.resolve("downloads")).toString();
        // Three 40 MB files: each is under the per-file cap, together they are over the
        // per-call one. The URLs are unreachable on purpose — if anything is fetched, the
        // failure will not be the one asserted here.
        stubMessageWithAttachments(
                attachment("1", "a.png", 40 * 1024 * 1024),
                attachment("2", "b.png", 40 * 1024 * 1024),
                attachment("3", "c.png", 40 * 1024 * 1024));

        assertThatThrownBy(() -> messageService.downloadAttachment(CHANNEL_ID, MESSAGE_ID, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("over the 100 MB per-call download limit");

        try (var entries = Files.list(Path.of(messageService.downloadRoot))) {
            assertThat(entries).as("nothing written before the limit was enforced").isEmpty();
        }
    }

    @Test
    void downloadAttachmentCollectsEveryFailureAndThrowsWhenNothingSaved(@TempDir Path dir) throws IOException {
        Path root = Files.createDirectory(dir.resolve("downloads"));
        messageService.downloadRoot = root.toString();
        // http:// is refused by RemoteFetchGuard on scheme alone, so this drives the collection
        // loop and the savedCount == 0 throw without touching the network.
        stubMessageWithAttachments(
                attachment("1", "a.png", 1024, "http://cdn.example/a.png"),
                attachment("2", "b.png", 1024, "http://cdn.example/b.png"));

        assertThatThrownBy(() -> messageService.downloadAttachment(CHANNEL_ID, MESSAGE_ID, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("No attachments were downloaded")
                // Both are named with their own reason, rather than the first failure aborting
                // the rest — that is the whole point of collecting instead of throwing.
                .hasMessageContaining("(ID 1)")
                .hasMessageContaining("(ID 2)")
                .hasMessageContaining("https scheme");

        try (var entries = Files.list(root)) {
            assertThat(entries).as("no .part files left behind by failed fetches").isEmpty();
        }
    }

    @Test
    void downloadAttachmentRefusesARootItCannotWriteTo(@TempDir Path dir) throws IOException {
        Path root = Files.createDirectory(dir.resolve("downloads"));
        if (!root.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Assumptions.abort("read-only directories are not enforced the same way here");
        }
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("r-xr-xr-x"));
        // root ignores the mode bits, so this asserts nothing when tests run as root — which
        // is exactly what happens in a container-based build.
        if (Files.isWritable(root)) {
            Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwxr-xr-x"));
            Assumptions.abort("running as a user that bypasses directory permissions");
        }
        messageService.downloadRoot = root.toString();

        try {
            // Nothing stubbed: if this reached Discord it would fail differently, which is the
            // point — a read-only bind mount must be caught before the CDN transfer, not after.
            assertThatThrownBy(() -> messageService.downloadAttachment(CHANNEL_ID, MESSAGE_ID, null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("not writable by this process");
        } finally {
            Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    @Test
    void downloadRootRejectsAFilesystemRootAndANonDirectory(@TempDir Path dir) throws IOException {
        // The refactor that split resolveRoot out kept the FILE_ROOT messages intact; these pin
        // that the DOWNLOAD_ROOT variable reports against its own name rather than the old one.
        messageService.downloadRoot = dir.getRoot().toString();
        assertThatThrownBy(() -> messageService.downloadAttachment(CHANNEL_ID, MESSAGE_ID, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("DISCORD_MCP_DOWNLOAD_ROOT must not be a filesystem root");

        messageService.downloadRoot = Files.writeString(dir.resolve("a-file"), "x").toString();
        assertThatThrownBy(() -> messageService.downloadAttachment(CHANNEL_ID, MESSAGE_ID, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("DISCORD_MCP_DOWNLOAD_ROOT is not a directory");
    }

    @Test
    void sanitizeFileNameBoundsBytesNotCharactersSoNonAsciiNamesStillFit() {
        // 120 CJK characters is 360 UTF-8 bytes, over ext4's 255-byte NAME_MAX. createTempFile
        // would succeed (its own name is short) and the rename would then fail ENAMETOOLONG on
        // a perfectly ordinary upload — only reachable once non-ASCII names were preserved.
        String longCjk = "写".repeat(200) + ".png";
        String sanitized = MessageService.sanitizeFileName(longCjk);

        assertThat(sanitized.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(200);
        // Room left for the caller's "<snowflake>-" prefix inside a 255-byte name.
        assertThat(("123456789012345678-" + sanitized).getBytes(StandardCharsets.UTF_8).length)
                .isLessThan(255);
        // The tail is kept, so the extension survives.
        assertThat(sanitized).endsWith(".png");
        // ASCII names still get the full budget rather than being cut to the byte count of the
        // worst case.
        assertThat(MessageService.sanitizeFileName("x".repeat(300) + ".png")).hasSize(200);
    }

    @Test
    void downloadAttachmentReportsSavedAndFailedTogether(@TempDir Path dir) throws IOException {
        Path root = Files.createDirectory(dir.resolve("downloads"));
        messageService.downloadRoot = root.toString();
        stubMessageWithAttachments(
                attachment("1", "good.png", 8, "https://cdn.example/good.png"),
                attachment("2", "bad.png", 8, "https://cdn.example/bad.png"));

        String result;
        try (MockedStatic<RemoteFetchGuard> guard = mockStatic(RemoteFetchGuard.class)) {
            guard.when(() -> RemoteFetchGuard.fetch(eq("https://cdn.example/good.png"), anyInt(), any()))
                    .thenReturn("poster!!".getBytes(StandardCharsets.UTF_8));
            guard.when(() -> RemoteFetchGuard.fetch(eq("https://cdn.example/bad.png"), anyInt(), any()))
                    .thenThrow(new IllegalArgumentException("Failed to download attachment from URL"));

            result = messageService.downloadAttachment(CHANNEL_ID, MESSAGE_ID, null);
        }

        // The header counts what landed, not what was asked for.
        assertThat(result).contains("Downloaded 1 of 2 attachment(s) to " + root);
        assertThat(result).contains("1-good.png");
        // The failure section is a contract the model reads and acts on, so pin its wording.
        assertThat(result).contains("Failed, and not saved. Re-running is safe");
        assertThat(result).contains("`bad.png` (ID 2): Failed to download attachment from URL");
        assertThat(Files.readString(root.resolve("1-good.png"))).isEqualTo("poster!!");
        try (var entries = Files.list(root)) {
            assertThat(entries).as("only the good one, and no .part left over").hasSize(1);
        }
    }

    @Test
    void downloadAttachmentStopsFetchingOnceTheCallsBudgetIsSpent(@TempDir Path dir) throws IOException {
        Path root = Files.createDirectory(dir.resolve("downloads"));
        messageService.downloadRoot = root.toString();
        // Sizes that pass the preflight, bodies that do not — the lying-metadata case the
        // running total exists for. Three attachments, each claiming 1 KB.
        stubMessageWithAttachments(
                attachment("1", "a.png", 1024, "https://cdn.example/a.png"),
                attachment("2", "b.png", 1024, "https://cdn.example/b.png"),
                attachment("3", "c.png", 1024, "https://cdn.example/c.png"));

        try (MockedStatic<RemoteFetchGuard> guard = mockStatic(RemoteFetchGuard.class)) {
            // Honour the guard's real contract: it never returns more than maxBytes, it throws.
            // A stub that hands back 60 MB for a 40 MB allowance asserts behaviour production
            // cannot reach.
            guard.when(() -> RemoteFetchGuard.fetch(any(), anyInt(), any()))
                    .thenThrow(new RemoteFetchGuard.TooLargeException("attachment exceeds the maximum allowed size"));

            assertThatThrownBy(() -> messageService.downloadAttachment(CHANNEL_ID, MESSAGE_ID, null))
                    .isInstanceOf(IllegalArgumentException.class);

            // Two fetches, not three: each rejection charges its allowance to the budget, so the
            // 100 MB total is spent after two 50 MB attempts and the third is never requested.
            // Counting only bytes *kept* would leave the total at zero and fetch all three.
            guard.verify(() -> RemoteFetchGuard.fetch(any(), anyInt(), any()), times(2));
        }
    }

    @Test
    void downloadAttachmentChargesRejectedBodiesToTheBudget(@TempDir Path dir) throws IOException {
        Path root = Files.createDirectory(dir.resolve("downloads"));
        messageService.downloadRoot = root.toString();
        stubMessageWithAttachments(
                attachment("1", "a.png", 1024, "https://cdn.example/a.png"),
                attachment("2", "b.png", 1024, "https://cdn.example/b.png"),
                attachment("3", "c.png", 1024, "https://cdn.example/c.png"));

        try (MockedStatic<RemoteFetchGuard> guard = mockStatic(RemoteFetchGuard.class)) {
            guard.when(() -> RemoteFetchGuard.fetch(any(), anyInt(), any()))
                    .thenThrow(new RemoteFetchGuard.TooLargeException("attachment exceeds the maximum allowed size"));

            assertThatThrownBy(() -> messageService.downloadAttachment(CHANNEL_ID, MESSAGE_ID, null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("No attachments were downloaded")
                    // The per-file limit bound the first two; the message says which limit it was.
                    .hasMessageContaining("the per-file limit")
                    // The third was never attempted, and the reason names the budget, not the file.
                    .hasMessageContaining("1 further attachment(s): not attempted")
                    .hasMessageContaining("100 MB total was already spent");
        }
    }

    @Test
    void aTransferThatDiesPartwayChargesWhatItAlreadyPulled(@TempDir Path dir) throws IOException {
        Path root = Files.createDirectory(dir.resolve("downloads"));
        messageService.downloadRoot = root.toString();
        stubMessageWithAttachments(
                attachment("1", "a.png", 1024, "https://cdn.example/a.png"),
                attachment("2", "b.png", 1024, "https://cdn.example/b.png"),
                attachment("3", "c.png", 1024, "https://cdn.example/c.png"));

        try (MockedStatic<RemoteFetchGuard> guard = mockStatic(RemoteFetchGuard.class)) {
            // A reset after 40 MB. The bandwidth is spent even though nothing reached disk, so
            // it has to charge the budget — otherwise ten of these pull ~400 MB while the
            // counter reads zero, which is the gap a size-only rejection check leaves open.
            guard.when(() -> RemoteFetchGuard.fetch(any(), anyInt(), any()))
                    .thenThrow(new RemoteFetchGuard.TransferFailedException(
                            "Failed to download attachment from URL", 40 * 1024 * 1024));

            assertThatThrownBy(() -> messageService.downloadAttachment(CHANNEL_ID, MESSAGE_ID, null))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("transfer failed after 40 MB");

            // 40 + 40 = 80 leaves 20 MB, so a third is still attempted; 120 would exceed the
            // budget, so there is no fourth. Three attachments, three attempts, budget spent.
            guard.verify(() -> RemoteFetchGuard.fetch(any(), anyInt(), any()), times(3));
        }
    }

    @Test
    void anOrdinaryFetchFailureDoesNotChargeTheBudget(@TempDir Path dir) throws IOException {
        Path root = Files.createDirectory(dir.resolve("downloads"));
        messageService.downloadRoot = root.toString();
        stubMessageWithAttachments(
                attachment("1", "a.png", 1024, "https://cdn.example/a.png"),
                attachment("2", "b.png", 1024, "https://cdn.example/b.png"),
                attachment("3", "c.png", 1024, "https://cdn.example/c.png"));

        try (MockedStatic<RemoteFetchGuard> guard = mockStatic(RemoteFetchGuard.class)) {
            // A 404 or an unreachable host spends no meaningful bandwidth, so all three are
            // still attempted. Charging the allowance for these would cut a call short over
            // failures that cost nothing.
            guard.when(() -> RemoteFetchGuard.fetch(any(), anyInt(), any()))
                    .thenThrow(new IllegalArgumentException("Failed to download attachment from URL"));

            assertThatThrownBy(() -> messageService.downloadAttachment(CHANNEL_ID, MESSAGE_ID, null))
                    .isInstanceOf(IllegalArgumentException.class);

            guard.verify(() -> RemoteFetchGuard.fetch(any(), anyInt(), any()), times(3));
        }
    }

    @Test
    void downloadAttachmentNamesTheFileThatIsTooBig(@TempDir Path dir) throws IOException {
        messageService.downloadRoot = Files.createDirectory(dir.resolve("downloads")).toString();
        // Inbound attachments are not bound by the send-side upload ceiling.
        stubMessageWithAttachments(attachment("7", "huge-poster.png", 80 * 1024 * 1024));

        assertThatThrownBy(() -> messageService.downloadAttachment(CHANNEL_ID, MESSAGE_ID, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("huge-poster.png")
                .hasMessageContaining("per-file download limit");
    }

    @Test
    void sanitizeFileNameReducesTraversalToASinglePathComponent(@TempDir Path dir) {
        // The name comes from whoever uploaded the file, so these are the inputs that matter.
        // The invariant is not "contains no dots" — a literal ".." inside a name is inert once
        // the separators are gone. It is that the result stays one component directly under the
        // root, which is what actually stops an escape.
        for (String hostile : List.of(
                "../../etc/cron.d/payload",
                "..\\..\\windows\\system32\\evil.dll",
                "C:evil.txt",
                "/etc/shadow",
                "....//....//passwd",
                "poster.png\u0000.sh")) {
            Path resolved = dir.resolve(MessageService.sanitizeFileName(hostile));
            assertThat(resolved.getParent()).as("sanitizing %s", hostile).isEqualTo(dir);
            assertThat(resolved.normalize()).as("normalizing %s", hostile).isEqualTo(resolved);
        }

        assertThat(MessageService.sanitizeFileName("..")).isEqualTo("attachment");
        assertThat(MessageService.sanitizeFileName(".hidden")).isEqualTo("hidden");
        assertThat(MessageService.sanitizeFileName("")).isEqualTo("attachment");
        assertThat(MessageService.sanitizeFileName(null)).isEqualTo("attachment");
        assertThat(MessageService.sanitizeFileName("poster-2026.png")).isEqualTo("poster-2026.png");
        // Non-ASCII names survive as themselves rather than becoming a row of underscores.
        assertThat(MessageService.sanitizeFileName("résumé.pdf")).isEqualTo("résumé.pdf");
        assertThat(MessageService.sanitizeFileName("写真.png")).isEqualTo("写真.png");
        // Windows reserves these whatever the extension, so they must not come through intact.
        assertThat(MessageService.sanitizeFileName("CON.png")).isEqualTo("_CON.png");
        assertThat(MessageService.sanitizeFileName("nul")).isEqualTo("_nul");
        assertThat(MessageService.sanitizeFileName("LPT1.txt")).isEqualTo("_LPT1.txt");
        assertThat(MessageService.sanitizeFileName("console.png")).isEqualTo("console.png");
        // Long names must stay usable, and the extension is the end worth keeping. The budget is
        // in bytes now, so an all-ASCII name gets the whole 200 of it.
        assertThat(MessageService.sanitizeFileName("x".repeat(300) + ".png")).hasSize(200).endsWith(".png");
    }

    @Test
    void writeIntoAllowedRootReplacesASymlinkRatherThanFollowingIt(@TempDir Path dir) throws IOException {
        Path root = Files.createDirectory(dir.resolve("downloads"));
        Path secret = Files.writeString(dir.resolve("secret.env"), "DISCORD_TOKEN=hunter2");
        Path link = root.resolve("123-poster.png");
        try {
            Files.createSymbolicLink(link, secret);
        } catch (IOException | UnsupportedOperationException e) {
            Assumptions.abort("symlink creation not permitted on this host");
        }

        Path saved = messageService.writeIntoAllowedRoot(root, "123", "poster.png", "new bytes".getBytes(StandardCharsets.UTF_8));

        assertThat(saved).isEqualTo(link);
        assertThat(Files.isSymbolicLink(saved)).isFalse();
        assertThat(Files.readString(saved)).isEqualTo("new bytes");
        // The whole point: a truncating write would have clobbered the target instead.
        assertThat(Files.readString(secret)).isEqualTo("DISCORD_TOKEN=hunter2");
    }

    @Test
    void writeIntoAllowedRootOverwritesInPlaceRatherThanAccumulatingDuplicates(@TempDir Path dir) throws IOException {
        Path root = Files.createDirectory(dir.resolve("downloads"));

        Path first = messageService.writeIntoAllowedRoot(root, "456", "poster.png", "v1".getBytes(StandardCharsets.UTF_8));
        Path second = messageService.writeIntoAllowedRoot(root, "456", "poster.png", "v2".getBytes(StandardCharsets.UTF_8));

        // Same attachment ID means the same path: the second write replaces the first
        // rather than leaving poster(1).png behind. Not idempotence — a real overwrite.
        assertThat(second).isEqualTo(first);
        assertThat(Files.readString(second)).isEqualTo("v2");
        try (var entries = Files.list(root)) {
            // Also pins that the temporary .part file did not survive the move.
            assertThat(entries).hasSize(1);
        }
    }

    @Test
    void writeIntoAllowedRootSavesGroupReadableFiles(@TempDir Path dir) throws IOException {
        Path root = Files.createDirectory(dir.resolve("downloads"));
        if (!root.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Assumptions.abort("no POSIX file permissions on this host");
        }

        Path saved = messageService.writeIntoAllowedRoot(
                root, "321", "poster.png", "bytes".getBytes(StandardCharsets.UTF_8));

        // rw-r-----, not createTempFile's 0600 and not a direct write's 0644. Group read is
        // what makes a shared-group deployment possible at all — nothing about the directory
        // can grant read on a 0600 file after the fact. Not world-readable, because these are
        // Discord attachments landing on a possibly shared host.
        assertThat(Files.getPosixFilePermissions(saved))
                .containsExactlyInAnyOrder(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.GROUP_READ);
    }

    @Test
    void writeIntoAllowedRootLeavesTheArchivedCopyIntactWhenTheWriteCannotComplete(@TempDir Path dir) throws IOException {
        Path root = Files.createDirectory(dir.resolve("downloads"));
        Path archived = messageService.writeIntoAllowedRoot(
                root, "789", "poster.png", "the good copy".getBytes(StandardCharsets.UTF_8));

        // A directory at the target name makes the move fail the way a full disk or a
        // killed process would, after the point where the old code had already unlinked.
        Path blocked = root.resolve("789-blocker");
        Files.createDirectory(blocked);
        Files.writeString(blocked.resolve("child"), "keeps the directory non-empty");

        assertThatThrownBy(() -> messageService.writeIntoAllowedRoot(
                root, "789", "blocker", "replacement".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Failed to save attachment");

        assertThat(Files.readString(archived)).isEqualTo("the good copy");
        try (var entries = Files.list(root)) {
            assertThat(entries).as("no .part file left behind").hasSize(2);
        }
    }

    @Test
    void publishMessageRequiresChannelIdAndMessageId() {
        assertThatThrownBy(() -> messageService.publishMessage("", MESSAGE_ID))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("channelId cannot be null");
        assertThatThrownBy(() -> messageService.publishMessage(CHANNEL_ID, " "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("messageId cannot be null");
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.NullAndEmptySource
    @SuppressWarnings("unchecked")
    void textSendAndEditKeepTheirOriginalResponses(String unused) {
        TextChannel channel = stubChannel();
        Message message = mock(Message.class);
        MessageCreateAction send = mock(MessageCreateAction.class);
        when(channel.sendMessage("hello")).thenReturn(send);
        when(send.complete()).thenReturn(message);
        when(message.getJumpUrl()).thenReturn(JUMP_URL);
        assertThat(messageService.sendMessage(CHANNEL_ID, "hello", unused, unused, null))
                .isEqualTo("Message sent successfully. Message link: " + JUMP_URL);

        RestAction<Message> retrieve = mock(RestAction.class);
        when(channel.retrieveMessageById(MESSAGE_ID)).thenReturn(retrieve);
        when(retrieve.complete()).thenReturn(message);
        MessageEditAction edit = mock(MessageEditAction.class);
        when(message.editMessage("updated")).thenReturn(edit);
        when(edit.complete()).thenReturn(message);
        assertThat(messageService.editMessage(CHANNEL_ID, MESSAGE_ID, "updated", unused, unused, null, unused))
                .isEqualTo("Message edited successfully. Message link: " + JUMP_URL);
    }

    @Test
    void rejectsConflictingArgumentsBeforeContactingDiscord() {
        assertThatThrownBy(() -> messageService.sendMessage(CHANNEL_ID, "text", "{}", null, null))
                .hasMessageContaining("exactly one");
        assertThatThrownBy(() -> messageService.sendMessage(CHANNEL_ID, "text", null, "[]", null))
                .hasMessage("filesJson requires payloadJson");
        assertThatThrownBy(() -> messageService.editMessage(CHANNEL_ID, MESSAGE_ID, null, null, null, 0, null))
                .hasMessageContaining("together");
        assertThatThrownBy(() -> messageService.editMessage(CHANNEL_ID, MESSAGE_ID, "text", "{}", null, null, null))
                .hasMessageContaining("exactly one");
        verifyNoInteractions(jda);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{"})
    void rejectsBlankOrMalformedEditPayloadBeforeContactingDiscord(String payload) {
        assertThatThrownBy(() -> messageService.editMessage(CHANNEL_ID, MESSAGE_ID, null, payload, null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("payloadJson");
        verifyNoInteractions(jda);
    }

    @Test
    void combinedSendChecksBroadcastAccessBeforeLookingUpTheChannel() {
        McpAccessPolicy policy = mock(McpAccessPolicy.class);
        doThrow(new SecurityException("Publication denied")).when(policy).requirePublishAccess();
        var service = new MessageService(jda, policy);
        assertThatThrownBy(() -> service.sendMessage(CHANNEL_ID, "text", null, null, true))
                .isInstanceOf(SecurityException.class);
        verifyNoInteractions(jda);
    }

    @Test
    void oversizedTextCrosspostNamesTheMessageArgumentBeforeContactingDiscord() {
        String text = "a".repeat(Message.MAX_CONTENT_LENGTH + 1);
        assertThatThrownBy(() -> messageService.sendMessage(CHANNEL_ID, text, null, null, true))
                .hasMessageContaining("message must be at most");
        verifyNoInteractions(jda);
    }

    @Test
    void richMessagesRequireTheSameGuildMessageChannelAsText() {
        assertThatThrownBy(() -> messageService.sendMessage(CHANNEL_ID, null, "{}", null, null))
                .hasMessage("Channel not found by channelId");
        assertThatThrownBy(() -> messageService.editMessage(CHANNEL_ID, MESSAGE_ID, null,
                "{\"content\":\"qa\"}", null, null, null))
                .hasMessage("Channel not found by channelId");
    }

    @Test
    void richSendRequiresExplicitReferencesToUseGuildMessageChannels() {
        stubChannel();
        when(jda.getGatewayIntents()).thenReturn(EnumSet.of(GatewayIntent.MESSAGE_CONTENT));
        assertThatThrownBy(() -> messageService.sendMessage(CHANNEL_ID, null, """
                {"message_reference":{"type":1,"channel_id":"111111111111111111","message_id":"456789012345678901"}}
                """, null, null)).hasMessage("The message reference must target a guild message channel");
    }

    @Test
    void forwardingRequiresMessageContentEvenWithRichMessagesEnabled() {
        stubChannel();
        when(jda.getGatewayIntents()).thenReturn(EnumSet.noneOf(GatewayIntent.class));
        assertThatThrownBy(() -> messageService.sendMessage(CHANNEL_ID, null, """
                {"message_reference":{"type":1,"channel_id":"345678901234567890","message_id":"456789012345678901"}}
                """, null, null)).hasMessage("Forwarding requires DISCORD_MCP_ENABLE_MESSAGE_CONTENT=true");
    }

    @Test
    void forwardingChecksReadAccessEvenWhenMessageContentIsEnabled() {
        stubChannel();
        when(jda.getGatewayIntents()).thenReturn(EnumSet.of(GatewayIntent.MESSAGE_CONTENT));
        McpAccessPolicy policy = mock(McpAccessPolicy.class);
        doThrow(new SecurityException("Forwarding denied")).when(policy).requireForwardAccess();
        var service = new MessageService(jda, policy);
        assertThatThrownBy(() -> service.sendMessage(CHANNEL_ID, null, """
                {"message_reference":{"type":1,"channel_id":"345678901234567890","message_id":"456789012345678901"}}
                """, null, null)).isInstanceOf(SecurityException.class);
        verify(policy).requireForwardAccess();
    }

    @ParameterizedTest
    @ValueSource(strings = {"2", "true", "\"01\""})
    void rejectsUnsupportedMessageReferenceTypes(String type) {
        stubChannel();
        String payload = """
                {"message_reference":{"type":%s,"message_id":"456789012345678901"}}
                """.formatted(type);
        assertThatThrownBy(() -> messageService.sendMessage(CHANNEL_ID, null, payload, null, null))
                .hasMessage("message_reference type must be 0 (reply) or 1 (forward)");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @SuppressWarnings("unchecked")
    void richEditsRequireBotAuthorshipAndOmitReferencedMessageBodies(boolean ownMessage) {
        TextChannel channel = stubChannel();
        SelfUser bot = mock(SelfUser.class);
        when(jda.getSelfUser()).thenReturn(bot);
        when(bot.getId()).thenReturn("111");
        when(bot.getIdLong()).thenReturn(111L);
        User author = mock(User.class);
        when(author.getIdLong()).thenReturn(ownMessage ? 111L : 222L);
        Message original = mock(Message.class);
        when(original.getAuthor()).thenReturn(author);
        RestAction<Message> retrieve = mock(RestAction.class);
        when(channel.retrieveMessageById(MESSAGE_ID)).thenReturn(retrieve);
        when(retrieve.complete()).thenReturn(original);
        DataObject discordMessage = DataObject.fromJson("""
                {"id":"456789012345678901","channel_id":"345678901234567890","flags":4,
                 "author":{"id":"%s"},"content":"top-level text","embeds":[{"title":"Agenda"}],
                 "referenced_message":{"content":"unrelated reply"},
                 "message_snapshots":[{"message":{"content":"unrelated forward"}}]}
                """.formatted(ownMessage ? "111" : "222"));
        try (var actions = mockConstruction(RestActionImpl.class,
                (action, call) -> when(action.complete()).thenReturn(discordMessage))) {
            if (!ownMessage) {
                assertThatThrownBy(() -> messageService.editMessage(CHANNEL_ID, MESSAGE_ID, null, "{\"flags\":4}",
                        null, null, null)).hasMessage("Only messages authored by this bot can be edited");
                assertThat(actions.constructed()).isEmpty();
                return;
            }
            String receipt = messageService.editMessage(CHANNEL_ID, MESSAGE_ID, null, "{\"flags\":4}",
                    null, null, null);
            assertThat(receipt).doesNotContain("referenced_message", "message_snapshots", "unrelated");
            DataObject result = DataObject.fromJson(receipt);
            assertThat(result.getString("id")).isEqualTo(MESSAGE_ID);
            assertThat(result.getInt("flags")).isEqualTo(4);
            assertThat(result.getString("content")).isEqualTo("top-level text");
            assertThat(result.getArray("embeds").length()).isEqualTo(1);
            assertThat(actions.constructed()).hasSize(1);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @SuppressWarnings("unchecked")
    void richSendReturnsOnlyTheRequestedChannelReceipt(boolean matchingChannel) {
        stubChannel();
        SelfUser bot = mock(SelfUser.class);
        when(jda.getSelfUser()).thenReturn(bot);
        when(bot.getId()).thenReturn("111");
        DataObject sent = DataObject.fromJson("""
                {"id":"456789012345678901","channel_id":"%s","author":{"id":"111"},"content":"agenda"}
                """.formatted(matchingChannel ? CHANNEL_ID : "111111111111111111"));
        try (var actions = mockConstruction(RestActionImpl.class,
                (action, call) -> when(action.complete()).thenReturn(sent))) {
            if (matchingChannel) {
                String receipt = messageService.sendMessage(CHANNEL_ID, null, "{\"content\":\"agenda\"}", null, null);
                assertThat(DataObject.fromJson(receipt).getString("content")).isEqualTo("agenda");
            } else {
                assertThatThrownBy(() -> messageService.sendMessage(CHANNEL_ID, null,
                        "{\"content\":\"agenda\",\"nonce\":\"1\",\"enforce_nonce\":true}", null, null))
                        .hasMessage("Discord returned a message in a different channel");
            }
            assertThat(actions.constructed()).hasSize(1);
        }
    }

    @ParameterizedTest
    @CsvSource({
            "success, published, 1, false",
            "success, published, 1, true",
            "rate limit, failed, 0, false",
            "transport error, unknown, 0, false",
            "already published, published, 1, false",
            "permission denied, failed, 0, false",
            "server error, unknown, 0, false"
    })
    @SuppressWarnings("unchecked")
    void combinedSendReturnsTheCreatedMessageEvenWhenCrosspostDoesNotComplete(
            String publicationOutcome, String status, int flags, boolean usePayload) {
        NewsChannel channel = mock(NewsChannel.class);
        Guild guild = mock(Guild.class);
        when(jda.getNewsChannelById(CHANNEL_ID)).thenReturn(channel);
        when(channel.getId()).thenReturn(CHANNEL_ID);
        when(channel.getGuild()).thenReturn(guild);
        when(guild.getId()).thenReturn("1");

        DataObject created = DataObject.empty().put("id", MESSAGE_ID).put("channel_id", CHANNEL_ID)
                .put("content", "Discord's stored text").put("flags", 0);
        if (usePayload) {
            SelfUser bot = mock(SelfUser.class);
            when(jda.getSelfUser()).thenReturn(bot);
            when(bot.getId()).thenReturn("111");
            created.put("author", DataObject.empty().put("id", "111"));
        }
        DataObject published = DataObject.fromJson(created.toString()).put("flags", 1);
        try (var actions = mockConstruction(RestActionImpl.class, (action, call) -> {
            Route.CompiledRoute route = (Route.CompiledRoute) call.arguments().get(1);
            if (call.getCount() == 1) {
                assertThat(route.getCompiledRoute()).isEqualTo("channels/" + CHANNEL_ID + "/messages");
                when(action.complete()).thenReturn(created);
            } else {
                assertThat(route.getCompiledRoute()).isEqualTo("channels/" + CHANNEL_ID + "/messages/"
                        + MESSAGE_ID + "/crosspost");
                Exception failure = switch (publicationOutcome) {
                    case "rate limit" -> new RateLimitedException("crosspost", 2500);
                    case "transport error" -> new IllegalStateException("Discord connection lost");
                    case "already published" -> crosspostError(400, ErrorResponse.ALREADY_CROSSPOSTED);
                    case "permission denied" -> crosspostError(403, ErrorResponse.MISSING_PERMISSIONS);
                    case "server error" -> crosspostError(500, ErrorResponse.SERVER_ERROR);
                    default -> null;
                };
                if (failure == null) {
                    when(action.complete(false)).thenReturn(published);
                } else {
                    when(action.complete(false)).thenThrow(failure);
                }
            }
        })) {
            String text = usePayload ? "" : "text";
            String payload = usePayload ? "{\"content\":\"text\"}" : null;
            DataObject result = DataObject.fromJson(messageService.sendMessage(CHANNEL_ID, text, payload, null, true));
            assertThat(result.getString("messageId")).isEqualTo(MESSAGE_ID);
            assertThat(result.getString("channelId")).isEqualTo(CHANNEL_ID);
            assertThat(result.getString("jumpUrl")).isEqualTo(JUMP_URL);
            assertThat(result.getString("content")).isEqualTo("Discord's stored text");
            assertThat(result.getInt("flags")).isEqualTo(flags);
            assertThat(result.getObject("publication").getString("status")).isEqualTo(status);
            if (usePayload) {
                DataObject receipt = result.getObject("message");
                assertThat(receipt.getString("id")).isEqualTo(MESSAGE_ID);
                assertThat(receipt.getString("content")).isEqualTo("Discord's stored text");
                assertThat(receipt.getInt("flags")).isEqualTo(flags);
            }
            if (publicationOutcome.equals("rate limit")) {
                assertThat(result.getObject("publication").getLong("retryAfterMillis")).isEqualTo(2500L);
            }
            assertThat(actions.constructed()).hasSize(2);
            verify(channel, never()).retrieveMessageById(any(String.class));
        }
    }

    private static ErrorResponseException crosspostError(int status, ErrorResponse discordError) {
        var rawResponse = new okhttp3.Response.Builder()
                .request(new Request.Builder().url("https://discord.com").build())
                .protocol(Protocol.HTTP_1_1).code(status).message("Crosspost test").build();
        var error = mock(ErrorResponseException.class);
        when(error.getResponse()).thenReturn(new Response(rawResponse, 0, Set.of()));
        when(error.getErrorResponse()).thenReturn(discordError);
        return error;
    }

    @Test
    void publishMessageRefusesChannelsThatAreNotAnnouncementChannels() {
        // A text channel with this ID exists, but no announcement channel does.
        stubChannel();

        assertThatThrownBy(() -> messageService.publishMessage(CHANNEL_ID, MESSAGE_ID))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Channel not found or is not an announcement channel");
    }

    @Test
    void publishMessageReportsAnAlreadyPublishedMessageWithoutPublishingAgain() {
        Message message = stubAnnouncement(EnumSet.of(Message.MessageFlag.CROSSPOSTED));

        assertThat(messageService.publishMessage(CHANNEL_ID, MESSAGE_ID))
                .isEqualTo("Message was already published. Message link: " + JUMP_URL);
        verify(message, never()).crosspost();
    }

    @Test
    @SuppressWarnings("unchecked")
    void publishMessagePublishesWithoutWaitingOnARateLimit() throws Exception {
        Message message = stubAnnouncement(EnumSet.noneOf(Message.MessageFlag.class));
        RestAction<Message> crosspost = mock(RestAction.class);
        Message published = mock(Message.class);
        when(published.getJumpUrl()).thenReturn(JUMP_URL);
        when(crosspost.complete(false)).thenReturn(published);
        when(message.crosspost()).thenReturn(crosspost);

        assertThat(messageService.publishMessage(CHANNEL_ID, MESSAGE_ID))
                .isEqualTo("Message published to following servers. Message link: " + JUMP_URL);
        verify(crosspost).complete(false);
    }

    @Test
    void publishMessageRefusesAMissingMessage() {
        stubAnnouncement((Message) null);

        assertThatThrownBy(() -> messageService.publishMessage(CHANNEL_ID, MESSAGE_ID))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Message not found by messageId");
    }

    @ParameterizedTest
    @CsvSource({
            "2500, retry in about 3 seconds",
            "1000, retry in about 1 second",
            "1, retry in about 1 second",
            "119000, retry in about 119 seconds",
            "120000, retry in about 2 minutes",
            "2874000, retry in about 48 minutes"
    })
    @SuppressWarnings("unchecked")
    void publishMessageReportsARateLimitWithTheRetryTime(long retryAfter, String phrase)
            throws Exception {
        Message message = stubAnnouncement(EnumSet.noneOf(Message.MessageFlag.class));
        RestAction<Message> crosspost = mock(RestAction.class);
        when(crosspost.complete(false)).thenThrow(new RateLimitedException("crosspost", retryAfter));
        when(message.crosspost()).thenReturn(crosspost);

        assertThatThrownBy(() -> messageService.publishMessage(CHANNEL_ID, MESSAGE_ID))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Discord is rate-limiting publishing in this channel; " + phrase);
    }

    private Message stubAnnouncement(EnumSet<Message.MessageFlag> flags) {
        Message message = mock(Message.class);
        when(message.getFlags()).thenReturn(flags);
        when(message.getJumpUrl()).thenReturn(JUMP_URL);
        return stubAnnouncement(message);
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void editsOnlyTheSelectedEmbedAndKeepsUnspecifiedProperties() {
        MessageEmbed first = new EmbedBuilder().setTitle("First").build();
        MessageEmbed second = new EmbedBuilder().setTitle("Old", "https://example.com/agenda")
                .setDescription("Old description").setFooter("Keep this").build();
        SelfUser bot = mock(SelfUser.class);
        when(bot.getIdLong()).thenReturn(123L);
        when(jda.getSelfUser()).thenReturn(bot);
        Message message = stubAnnouncement(mock(Message.class));
        when(message.getAuthor()).thenReturn(bot);
        when(message.getEmbeds()).thenReturn(List.of(first, second));
        MessageEditAction edit = mock(MessageEditAction.class);
        when(message.editMessageEmbeds(any(List.class))).thenReturn(edit);
        when(edit.complete()).thenReturn(message);
        when(message.getJumpUrl()).thenReturn(JUMP_URL);

        String result = messageService.editMessage(CHANNEL_ID, MESSAGE_ID, "", null, null, 1, """
                {"title":"New","description":null,"color":1193046,
                 "author":{"name":"Staff","url":"https://example.com"},
                 "footer":{"text":"Keep this"},
                 "image":{"url":"https://example.com/agenda.png"},
                 "fields":[{"name":"Time","value":"Tomorrow","inline":true}]}
                """);

        ArgumentCaptor<List<MessageEmbed>> replacement = ArgumentCaptor.forClass(List.class);
        verify(message).editMessageEmbeds(replacement.capture());
        verify(message, never()).editMessage(any(CharSequence.class));
        assertThat(replacement.getValue()).hasSize(2);
        assertThat(replacement.getValue().get(0)).isSameAs(first);
        MessageEmbed edited = replacement.getValue().get(1);
        assertThat(edited.getTitle()).isEqualTo("New");
        assertThat(edited.getDescription()).isNull();
        assertThat(edited.getUrl()).isEqualTo("https://example.com/agenda");
        assertThat(edited.getFooter()).isEqualTo(second.getFooter());
        assertThat(edited.getColorRaw()).isEqualTo(1193046);
        assertThat(edited.getAuthor().getName()).isEqualTo("Staff");
        assertThat(edited.getImage().getUrl()).isEqualTo("https://example.com/agenda.png");
        assertThat(edited.getFields()).singleElement().satisfies(field -> {
            assertThat(field.getName()).isEqualTo("Time");
            assertThat(field.getValue()).isEqualTo("Tomorrow");
        });
        assertThat(result).contains(JUMP_URL);
    }

    @Test
    void refusesToEditAnEmbedAuthoredByAnotherUser() {
        SelfUser bot = mock(SelfUser.class);
        when(bot.getIdLong()).thenReturn(123L);
        when(jda.getSelfUser()).thenReturn(bot);
        Message message = stubAnnouncement(mock(Message.class));
        User author = mock(User.class);
        when(author.getIdLong()).thenReturn(456L);
        when(message.getAuthor()).thenReturn(author);

        assertThatThrownBy(() -> messageService.editMessage(
                CHANNEL_ID, MESSAGE_ID, null, null, null, 0, "{\"title\":\"New\"}"))
                .hasMessage("Only messages authored by this bot can be edited");
        verify(message, never()).editMessageEmbeds(any(List.class));
    }

    @ParameterizedTest
    @CsvSource({
            "index, Embed index is outside",
            "type, non-rich embeds",
            "length, combined embed text",
            "url, same URL"
    })
    void preventsAnEmbedPatchFromChangingOrDroppingSiblings(String refusal, String expected) {
        SelfUser bot = mock(SelfUser.class);
        when(jda.getSelfUser()).thenReturn(bot);
        Message message = stubAnnouncement(mock(Message.class));
        when(message.getAuthor()).thenReturn(bot);
        MessageEmbed target = new EmbedBuilder().setTitle("Old", "https://example.com/agenda").build();
        MessageEmbed sibling = mock(MessageEmbed.class);
        when(sibling.getType()).thenReturn(refusal.equals("type") ? EmbedType.VIDEO : EmbedType.RICH);
        if (refusal.equals("length")) {
            when(sibling.getLength()).thenReturn(6000);
        }
        if (refusal.equals("url")) {
            when(sibling.getUrl()).thenReturn(target.getUrl());
        }
        when(message.getEmbeds()).thenReturn(List.of(target, sibling));

        int index = refusal.equals("index") ? 2 : 0;
        assertThatThrownBy(() -> messageService.editMessage(CHANNEL_ID, MESSAGE_ID,
                null, null, null, index, "{\"title\":\"New\"}")).hasMessageContaining(expected);
        verify(message, never()).editMessageEmbeds(any(List.class));
    }

    @Test
    void malformedEmbedPatchNamesItsArgument() {
        assertThatThrownBy(() -> messageService.editMessage(CHANNEL_ID, MESSAGE_ID, null, null, null, 0, ""))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("embedPatchJson");
        verifyNoInteractions(jda);
    }

    @Test
    void invalidEmbedTimestampNamesTheFieldBeforeAnyDiscordCall() {
        assertThatThrownBy(() -> messageService.editMessage(CHANNEL_ID, MESSAGE_ID, null, null, null, 0,
                "{\"timestamp\":\"tomorrow\"}")).hasMessage("Invalid or unsupported embed property: timestamp");
        verifyNoInteractions(jda);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            color | {"color":16777216}
            author | {"author":{"url":"https://example.com"}}
            footer | {"footer":{"text":"Footer","unknown":"value"}}
            image | {"image":{"url":3}}
            fields | {"fields":[{"name":"Time","value":"Now","inline":"yes"}]}
            """)
    void invalidEmbedPropertiesNameTheFieldBeforeAnyDiscordCall(String field, String patch) {
        assertThatThrownBy(() -> messageService.editMessage(CHANNEL_ID, MESSAGE_ID, null, null, null, 0, patch))
                .hasMessage("Invalid or unsupported embed property: " + field);
        verifyNoInteractions(jda);
    }

    @Test
    void embedPatchRejectsEmptyEmbedsAndDiscordFieldLimits() {
        SelfUser bot = mock(SelfUser.class);
        when(jda.getSelfUser()).thenReturn(bot);
        Message message = stubAnnouncement(mock(Message.class));
        when(message.getAuthor()).thenReturn(bot);
        when(message.getEmbeds()).thenReturn(List.of(new EmbedBuilder().setTitle("Only property").build()));
        assertThatThrownBy(() -> messageService.editMessage(CHANNEL_ID, MESSAGE_ID, null, null, null, 0,
                "{\"title\":null}")).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("embedPatchJson would leave an empty embed");
        String fields = String.join(",", Collections.nCopies(MessageEmbed.MAX_FIELD_AMOUNT + 1,
                "{\"name\":\"Time\",\"value\":\"Now\"}"));
        assertThatThrownBy(() -> messageService.editMessage(CHANNEL_ID, MESSAGE_ID, null, null, null, 0,
                "{\"fields\":[" + fields + "]}")).hasMessage("Invalid or unsupported embed property: fields");
        String longField = "{\"name\":\"Time\",\"value\":\"" + "a".repeat(MessageEmbed.VALUE_MAX_LENGTH) + "\"}";
        String longFields = String.join(",", Collections.nCopies(6, longField));
        assertThatThrownBy(() -> messageService.editMessage(CHANNEL_ID, MESSAGE_ID, null, null, null, 0,
                "{\"fields\":[" + longFields + "]}")).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The combined embed text exceeds Discord's 6000-character limit");
        verify(message, never()).editMessageEmbeds(any(List.class));
    }

    @Test
    void patchCannotSilentlyRemoveAnEmbedUrlWithItsTitle() {
        SelfUser bot = mock(SelfUser.class);
        when(jda.getSelfUser()).thenReturn(bot);
        Message message = stubAnnouncement(mock(Message.class));
        when(message.getAuthor()).thenReturn(bot);
        MessageEmbed embed = new EmbedBuilder().setTitle("Agenda", "https://example.com/agenda")
                .setDescription("Keep this").build();
        when(message.getEmbeds()).thenReturn(List.of(embed));
        assertThatThrownBy(() -> messageService.editMessage(CHANNEL_ID, MESSAGE_ID, null, null, null, 0,
                "{\"title\":null}")).hasMessage("An embed URL requires a title. Clear url together with title.");
        assertThat(embed.toData().getString("title")).isEqualTo("Agenda");
        assertThat(embed.toData().getString("url")).isEqualTo("https://example.com/agenda");
        verify(message, never()).editMessageEmbeds(any(List.class));
    }

    @SuppressWarnings("unchecked")
    private Message stubAnnouncement(Message message) {
        NewsChannel channel = mock(NewsChannel.class);
        when(jda.getNewsChannelById(CHANNEL_ID)).thenReturn(channel);
        RestAction<Message> retrieve = mock(RestAction.class);
        when(retrieve.complete()).thenReturn(message);
        when(channel.retrieveMessageById(MESSAGE_ID)).thenReturn(retrieve);
        return message;
    }

    private Message.Attachment attachment(String id, String fileName, int size) {
        return attachment(id, fileName, size, null);
    }

    private Message.Attachment attachment(String id, String fileName, int size, String url) {
        Message.Attachment attachment = mock(Message.Attachment.class);
        when(attachment.getId()).thenReturn(id);
        when(attachment.getFileName()).thenReturn(fileName);
        when(attachment.getSize()).thenReturn(size);
        if (url != null) {
            when(attachment.getUrl()).thenReturn(url);
        }
        return attachment;
    }

    @SuppressWarnings("unchecked")
    private void stubMessageWithAttachments(Message.Attachment... attachments) {
        TextChannel channel = stubChannel();
        Message message = mock(Message.class);
        RestAction<Message> retrieve = mock(RestAction.class);
        when(channel.retrieveMessageById(MESSAGE_ID)).thenReturn(retrieve);
        when(retrieve.complete()).thenReturn(message);
        when(message.getAttachments()).thenReturn(List.of(attachments));
    }

    private TextChannel stubChannel() {
        TextChannel channel = mock(TextChannel.class);
        when(jda.getTextChannelById(CHANNEL_ID)).thenReturn(channel);
        return channel;
    }

    @SuppressWarnings("unchecked")
    private RestAction<List<Message>> restAction(List<Message> messages) {
        RestAction<List<Message>> action = mock(RestAction.class);
        when(action.complete()).thenReturn(messages);
        return action;
    }

    private Message message(String messageId, String authorId, String username, String content) {
        User author = mock(User.class);
        when(author.getId()).thenReturn(authorId);
        when(author.getName()).thenReturn(username);

        Message message = mock(Message.class);
        when(message.getId()).thenReturn(messageId);
        when(message.getAuthor()).thenReturn(author);
        when(message.getTimeCreated()).thenReturn(OffsetDateTime.parse("2026-05-26T00:00:00Z"));
        when(message.getContentRaw()).thenReturn(content);
        when(message.getContentDisplay()).thenReturn(content);
        when(message.getAttachments()).thenReturn(List.of());
        return message;
    }
}
