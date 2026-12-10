package dev.saseq.services;

import dev.saseq.DiscordSnowflake;
import dev.saseq.configs.McpAccessPolicy;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.EmbedType;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.dv8tion.jda.api.requests.Method;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.requests.RestAction;
import net.dv8tion.jda.api.requests.Route;
import net.dv8tion.jda.api.entities.MessageHistory;
import net.dv8tion.jda.api.entities.MessageReference;
import net.dv8tion.jda.api.entities.MessageType;
import net.dv8tion.jda.api.entities.channel.concrete.NewsChannel;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel;
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel;
import net.dv8tion.jda.api.entities.emoji.Emoji;
import net.dv8tion.jda.api.exceptions.RateLimitedException;
import net.dv8tion.jda.api.exceptions.ParsingException;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.utils.FileUpload;
import net.dv8tion.jda.api.utils.data.DataArray;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.internal.requests.RestActionImpl;
import okhttp3.RequestBody;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

@Service
public class MessageService {
    private static final Set<String> MESSAGE_RECEIPT_FIELDS = Set.of(
            "id", "channel_id", "flags", "type", "timestamp", "edited_timestamp", "message_reference");
    private static final Set<String> OWN_MESSAGE_FIELDS = Set.of(
            "content", "embeds", "components", "attachments", "poll", "sticker_items", "tts",
            "nonce", "mentions", "mention_roles", "mention_everyone");

    private final JDA jda;
    private final McpAccessPolicy accessPolicy;

    /**
     * The only directory {@code send_file} may read local paths from. Unset disables local
     * paths entirely. Package-private so tests can set it without Spring.
     *
     * <p>Not the only tool that reads it: {@code set_guild_scheduled_event_image} binds the same
     * {@code DISCORD_MCP_FILE_ROOT}. Said here because this is the field a maintainer reaches
     * first when they follow the variable in from {@code send_file}, and the sole-reader claim
     * this doc used to make is exactly the one that stopped being true.
     */
    @Value("${DISCORD_MCP_FILE_ROOT:}")
    String fileRoot;

    /**
     * The only directory {@code download_attachment} may write to.
     *
     * <p>Deliberately a separate variable with <b>no fallback</b> to {@link #fileRoot}. Reading
     * a directory and writing to it are different grants, and an existing deployment set
     * {@code DISCORD_MCP_FILE_ROOT} to opt into the first one only. Falling back would mean
     * upgrading the jar silently hands an LLM-driven tool write access to a directory chosen
     * for uploads, with no configuration change and nothing to notice. Unset means downloads
     * are refused, which matches how {@code fileRoot} already behaves.
     */
    @Value("${DISCORD_MCP_DOWNLOAD_ROOT:}")
    String downloadRoot;

    public MessageService(JDA jda, McpAccessPolicy accessPolicy) {
        this.jda = jda;
        this.accessPolicy = accessPolicy;
    }

    /**
     * Helper method to get a MessageChannel by ID, checking both text channels and thread channels.
     */
    private MessageChannel getMessageChannelById(String channelId) {
        // First try text channel
        TextChannel textChannel = jda.getTextChannelById(channelId);
        if (textChannel != null) {
            return textChannel;
        }
        // Then try news/announcement channel
        NewsChannel newsChannel = jda.getNewsChannelById(channelId);
        if (newsChannel != null) {
            return newsChannel;
        }
        // Then try thread channel
        ThreadChannel threadChannel = jda.getThreadChannelById(channelId);
        if (threadChannel != null) {
            return threadChannel;
        }
        return null;
    }

    /**
     * Sends a message to a specified Discord channel.
     *
     * @param channelId The ID of the channel where the message will be sent.
     * @param message   The content of the message to be sent.
     * @return A confirmation message with a link to the sent message.
     */
    @Tool(name = "send_message", description = "Send a message using text or a Discord JSON payload. "
            + "Payload sends return the created message as JSON.")
    public String sendMessage(@ToolParam(description = "Discord channel ID") String channelId,
                              @ToolParam(description = "Message content for a text-only send",
                                      required = false) String message,
                              @ToolParam(description = "Discord Create Message JSON body, including embeds or "
                                      + "components. Omit message.",
                                      required = false) String payloadJson,
                              @ToolParam(description = "JSON array of uploads with id, filename, dataBase64, "
                                      + "and optional contentType. Requires payloadJson.",
                                      required = false) String filesJson,
                              @ToolParam(description = "Publish to followers after sending to an announcement "
                                      + "channel. Defaults to false and requires publish_message access. Returns the "
                                      + "message ID and publication status. Retry unconfirmed or temporarily failed "
                                      + "publication with publish_message for that ID.",
                                      required = false) Boolean crosspost) {
        if (channelId == null || channelId.isEmpty()) {
            throw new IllegalArgumentException("channelId cannot be null");
        }
        payloadJson = omitBlank(payloadJson);
        if (payloadJson != null) {
            message = omitBlank(message);
        }
        filesJson = omitBlank(filesJson);
        if ((message == null) == (payloadJson == null) || (message != null && message.isEmpty())) {
            throw new IllegalArgumentException("Provide exactly one of nonempty message or payloadJson");
        }
        requirePayloadForFiles(payloadJson, filesJson);
        if (Boolean.TRUE.equals(crosspost)) {
            if (message != null && message.length() > Message.MAX_CONTENT_LENGTH) {
                throw new IllegalArgumentException("message must be at most " + Message.MAX_CONTENT_LENGTH + " characters");
            }
            accessPolicy.requirePublishAccess();
            String destinationId = DiscordSnowflake.canonicalize(channelId);
            NewsChannel announcement = jda.getNewsChannelById(destinationId);
            if (announcement == null) {
                throw new IllegalArgumentException("Channel not found or is not an announcement channel");
            }
            String body = payloadJson != null ? payloadJson : DataObject.empty().put("content", message).toString();
            return sendAndPublish(announcement, body, filesJson, payloadJson != null);
        }
        if (payloadJson != null) {
            String targetId = DiscordSnowflake.canonicalize(channelId);
            if (getMessageChannelById(targetId) == null) {
                throw new IllegalArgumentException("Channel not found by channelId");
            }
            return messageReceipt(createMessage(targetId, payloadJson, filesJson)).toString();
        }

        MessageChannel channel = getMessageChannelById(channelId);
        if (channel == null) {
            throw new IllegalArgumentException("Channel not found by channelId");
        }
        Message sentMessage = channel.sendMessage(message).complete();
        return "Message sent successfully. Message link: " + sentMessage.getJumpUrl();
    }

    /**
     * Sends a file (attachment) to a specified Discord channel.
     *
     * @param channelId The ID of the channel where the file will be sent.
     * @param filePath  Absolute path to a local file to upload.
     * @param fileUrl   Direct URL to a file to upload (alternative to filePath).
     * @param fileData  File contents as base64 (Data URI or raw) to upload (alternative to filePath).
     * @param fileName  File name to use for base64 input (and to override the name otherwise).
     * @param message   Optional text content to accompany the file.
     * @return A confirmation message with a link to the sent message.
     */
    @Tool(name = "send_file", description = "Send a file (attachment) to a specific channel. Provide the file as a local filePath OR a direct fileUrl OR base64 fileData (with fileName). Optionally include a text message. Max 50MB — Discord accepts that only on boosted guilds; on an unboosted one it caps at 25MB and rejects larger uploads itself.")
    public String sendFile(@ToolParam(description = "Discord channel ID") String channelId,
                           @ToolParam(description = "Absolute path to a local file to upload", required = false) String filePath,
                           @ToolParam(description = "Direct URL to a file to upload (alternative to filePath)", required = false) String fileUrl,
                           @ToolParam(description = "File contents as base64 Data URI or raw base64 (alternative to filePath; requires fileName)", required = false) String fileData,
                           @ToolParam(description = "File name to use for base64 fileData, or to override the upload name", required = false) String fileName,
                           @ToolParam(description = "Optional text message to accompany the file", required = false) String message) {
        if (channelId == null || channelId.isEmpty()) {
            throw new IllegalArgumentException("channelId cannot be null");
        }

        MessageChannel channel = getMessageChannelById(channelId);
        if (channel == null) {
            throw new IllegalArgumentException("Channel not found by channelId");
        }

        ResolvedFile resolvedFile = resolveFile(filePath, fileUrl, fileData, fileName);
        if (resolvedFile.bytes().length > MAX_UPLOAD_BYTES) {
            throw new IllegalArgumentException("File exceeds the " + FileSizes.format(MAX_UPLOAD_BYTES)
                    + " limit (" + FileSizes.format(resolvedFile.bytes().length) + "). Discord's own"
                    + " ceiling is lower below boost tier 2, so a smaller file may still be rejected there.");
        }

        FileUpload fileUpload = FileUpload.fromData(resolvedFile.bytes(), resolvedFile.name());
        Message sentMessage;
        if (message != null && !message.isEmpty()) {
            sentMessage = channel.sendFiles(fileUpload).setContent(message).complete();
        } else {
            sentMessage = channel.sendFiles(fileUpload).complete();
        }
        return "File sent successfully. Message link: " + sentMessage.getJumpUrl();
    }

    private record ResolvedFile(byte[] bytes, String name) {
    }

    // Discord's own upload ceiling, which depends on the guild's boost level: 25 MB
    // unboosted, 50 MB at tier 2, 100 MB at tier 3. Set to the tier-2 value so boosted
    // guilds are not blocked by a limit of ours that is stricter than Discord's. An
    // unboosted guild gets Discord's own rejection instead of this one, which is the
    // correct authority for a limit we cannot determine locally.
    private static final int MAX_UPLOAD_BYTES = 50 * 1024 * 1024;

    private ResolvedFile resolveFile(String filePath, String fileUrl, String fileData, String fileName) {
        boolean hasPath = filePath != null && !filePath.isBlank();
        boolean hasUrl = fileUrl != null && !fileUrl.isBlank();
        boolean hasData = fileData != null && !fileData.isBlank();

        int provided = (hasPath ? 1 : 0) + (hasUrl ? 1 : 0) + (hasData ? 1 : 0);
        if (provided == 0) {
            throw new IllegalArgumentException("One of 'filePath', 'fileUrl', or 'fileData' (base64) must be provided");
        }
        if (provided > 1) {
            throw new IllegalArgumentException("Provide only one of 'filePath', 'fileUrl', or 'fileData', not multiple");
        }

        boolean hasName = fileName != null && !fileName.isEmpty();
        if (hasPath) {
            return readLocalFile(filePath, hasName ? fileName : null);
        }
        if (hasUrl) {
            return new ResolvedFile(downloadFile(fileUrl), hasName ? fileName : extractFileNameFromUrl(fileUrl));
        }
        if (!hasName) {
            throw new IllegalArgumentException("'fileName' is required when providing base64 'fileData'");
        }
        return new ResolvedFile(decodeBase64(fileData), fileName);
    }

    private ResolvedFile readLocalFile(String filePath, String overrideName) {
        // Confinement and the bounded read both live in LocalFileGuard so that the next tool to
        // accept a local path cannot reintroduce either gap by writing its own version. See the
        // class doc there for why that is not hypothetical.
        LocalFileGuard.ConfinedPath path =
                LocalFileGuard.resolveWithinRoot(filePath, allowedRoot(), "filePath", "upload");
        byte[] bytes = LocalFileGuard.readBounded(path, MAX_UPLOAD_BYTES, "file");
        String name = overrideName != null ? overrideName : path.path().getFileName().toString();
        return new ResolvedFile(bytes, name);
    }

    /**
     * The resolved root local uploads may come from.
     *
     * <p>Without this, send_file with an absolute filePath will read anything the process can
     * read and post it to Discord. On a host where the service loads secrets from the
     * environment, that is a one-call credential exfiltration path reachable by prompt
     * injection. Set DISCORD_MCP_FILE_ROOT to the only directory uploads may come from.
     *
     * <p>Unset means local filePath uploads are refused entirely. That is the safe default:
     * callers can still use fileUrl or base64 fileData.
     */
    private LocalFileGuard.Root allowedRoot() {
        if (fileRoot == null || fileRoot.isBlank()) {
            throw new IllegalArgumentException(
                    "Local filePath uploads are disabled. Set DISCORD_MCP_FILE_ROOT to an "
                            + "allowed directory, or supply fileUrl or base64 fileData instead.");
        }
        return LocalFileGuard.resolveRoot(fileRoot, "DISCORD_MCP_FILE_ROOT");
    }

    /**
     * Deliberately a {@link Path}, not a {@link LocalFileGuard.Root}.
     *
     * <p>{@code Root} is what {@code resolveWithinRoot} confines a caller-supplied path against.
     * This directory is written to, never read from by path, so it has no business being one —
     * and if it were, {@code resolveWithinRoot(filePath, allowedDownloadRoot(), ...)} would
     * type-check. See {@link LocalFileGuard.Root} for how far that goes and what it does not do.
     */
    private Path allowedDownloadRoot() {
        if (downloadRoot == null || downloadRoot.isBlank()) {
            throw new IllegalArgumentException(
                    "Attachment downloads are disabled. Set DISCORD_MCP_DOWNLOAD_ROOT to the "
                            + "directory this server may write downloads into. It is separate "
                            + "from DISCORD_MCP_FILE_ROOT on purpose: read and write are "
                            + "different grants.");
        }
        Path root = LocalFileGuard.resolveRoot(downloadRoot, "DISCORD_MCP_DOWNLOAD_ROOT").path();
        // Existing and writable are different things, and a read-only bind mount is a common
        // way to get the first without the second. Without this probe the failure surfaces only
        // at createTempFile, by which point the whole 100 MB budget may already have been pulled
        // from the CDN to be thrown away. Same reasoning as resolving the root before fetching:
        // spend the cheap check first.
        // Cheap check first: it costs no file at all, and catches the ordinary permissions case
        // so the probe below only runs where it might actually tell us something new. isWritable
        // alone is not enough — it can report true for a read-only bind mount.
        if (!Files.isWritable(root)) {
            throw new IllegalArgumentException(
                    "DISCORD_MCP_DOWNLOAD_ROOT is not writable by this process: " + root
                            + ". Nothing was downloaded.");
        }
        // Every download creates a temp file and renames it. Windows and NFSv4 ACLs grant those
        // separately, so both are probed — and replacement is a third right, deliberately not
        // probed, so a directory that only allows new files still works for first downloads.
        // Untestable on POSIX, where rename needs the same directory write bit as create.
        Path probe = null;
        try {
            probe = Files.createTempFile(root, ".writable-", ".probe");
            Path renamed = root.resolve(probe.getFileName().toString() + ".moved");
            Files.move(probe, renamed);
            probe = renamed;
        } catch (IOException e) {
            // Claims only what the probe observed: a full disk or an fd limit lands here too,
            // and calling either a permissions problem sends someone to fix the wrong thing.
            throw new IllegalArgumentException(
                    "Could not create and rename a file in DISCORD_MCP_DOWNLOAD_ROOT, which "
                            + "saving an attachment requires: " + root
                            + " (" + e.getMessage() + "). Nothing was downloaded.");
        } finally {
            // Best-effort: a failed delete does not mean the directory cannot be written to,
            // which the probe above establishes directly.
            deleteQuietly(probe);
        }
        return root;
    }

    /** Best-effort removal of a scratch file, where failing to clean up is not worth an error. */
    private static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // Nothing to do, and nothing worth failing the call over.
        }
    }

    private byte[] downloadFile(String url) {
        // Delegated to the shared guard: https only, public host, no redirect
        // following, bounded read. An unguarded fetch here would be an SSRF
        // vector reachable by any MCP client.
        return RemoteFetchGuard.fetch(url, MAX_UPLOAD_BYTES, "file");
    }

    private byte[] decodeBase64(String data) {
        String base64Data;
        if (data.startsWith("data:")) {
            int commaIndex = data.indexOf(',');
            if (commaIndex == -1) {
                throw new IllegalArgumentException("Invalid Data URI format. Expected: data:<mime>;base64,<data>");
            }
            base64Data = data.substring(commaIndex + 1);
        } else {
            base64Data = data;
        }
        try {
            return Base64.getDecoder().decode(base64Data);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid base64 fileData: " + e.getMessage());
        }
    }

    private String extractFileNameFromUrl(String url) {
        String path = url;
        int queryIndex = path.indexOf('?');
        if (queryIndex != -1) {
            path = path.substring(0, queryIndex);
        }
        int lastSlash = path.lastIndexOf('/');
        String name = lastSlash != -1 ? path.substring(lastSlash + 1) : path;
        return name.isEmpty() ? "file" : name;
    }

    /**
     * Edits an existing message in a specified Discord channel.
     *
     * @param channelId  The ID of the channel containing the message.
     * @param messageId  The ID of the message to be edited.
     * @param newMessage The new content for the message.
     * @return A confirmation message with a link to the edited message.
     */
    @Tool(name = "edit_message", description = "Edit message text, apply a Discord JSON payload, "
            + "or patch one existing embed in place. JSON payload edits return the updated message as JSON.")
    public String editMessage(@ToolParam(description = "Discord channel ID") String channelId,
                              @ToolParam(description = "Specific message ID") String messageId,
                              @ToolParam(description = "Replacement text", required = false) String newMessage,
                              @ToolParam(description = "Discord Edit Message JSON body for a bot-authored message. "
                                      + "Omit fields to keep them. "
                                      + "Supplied arrays replace existing arrays. When supplying attachments, "
                                      + "include retained and new IDs. Omit attachments to keep existing files and append new ones.",
                                      required = false) String payloadJson,
                              @ToolParam(description = "JSON array of uploads with id, filename, dataBase64, "
                                      + "and optional contentType. Requires payloadJson.",
                                      required = false) String filesJson,
                              @ToolParam(description = "Zero-based embed index, paired with embedPatchJson",
                                      required = false) Integer embedIndex,
                              @ToolParam(description = "JSON object of embed properties to replace. Omit properties "
                                      + "to keep them. Null removes a property. Provide complete objects or arrays "
                                      + "for replaced properties.",
                                      required = false) String embedPatchJson) {
        if (channelId == null || channelId.isEmpty()) {
            throw new IllegalArgumentException("channelId cannot be null");
        }
        if (messageId == null || messageId.isEmpty()) {
            throw new IllegalArgumentException("messageId cannot be null");
        }
        payloadJson = omitBlank(payloadJson);
        if (payloadJson != null || embedIndex != null) {
            newMessage = omitBlank(newMessage);
        }
        if (embedIndex == null) {
            embedPatchJson = omitBlank(embedPatchJson);
        }
        filesJson = omitBlank(filesJson);
        if ((embedIndex == null) != (embedPatchJson == null)) {
            throw new IllegalArgumentException("Provide embedIndex and embedPatchJson together");
        }
        int modes = (newMessage == null ? 0 : 1) + (payloadJson == null ? 0 : 1) + (embedIndex == null ? 0 : 1);
        if (modes != 1 || (newMessage != null && newMessage.isEmpty())) {
            throw new IllegalArgumentException("Provide exactly one of nonempty newMessage, payloadJson, or an embed patch");
        }
        requirePayloadForFiles(payloadJson, filesJson);
        if (payloadJson != null) {
            MessagePayload.Edit request = MessagePayload.prepareEdit(payloadJson, filesJson);
            String targetId = DiscordSnowflake.canonicalize(channelId);
            MessageChannel channel = getMessageChannelById(targetId);
            if (channel == null) {
                throw new IllegalArgumentException("Channel not found by channelId");
            }
            String targetMessageId = DiscordSnowflake.canonicalize(messageId);
            Message original = channel.retrieveMessageById(targetMessageId).complete();
            requireBotAuthor(original);
            RequestBody body = request.body(original.getAttachments().stream().map(Message.Attachment::getId).toList());
            DataObject edited = messageAction(Route.Messages.EDIT_MESSAGE.compile(targetId, targetMessageId), body)
                    .complete();
            return messageReceipt(edited).toString();
        }
        if (embedIndex != null) {
            return editMessageEmbed(channelId, messageId, embedIndex, embedPatchJson);
        }

        MessageChannel channel = getMessageChannelById(channelId);
        if (channel == null) {
            throw new IllegalArgumentException("Channel not found by channelId");
        }
        Message messageById = channel.retrieveMessageById(messageId).complete();
        if (messageById == null) {
            throw new IllegalArgumentException("Message not found by messageId");
        }
        Message editedMessage = messageById.editMessage(newMessage).complete();
        return "Message edited successfully. Message link: " + editedMessage.getJumpUrl();
    }

    private String editMessageEmbed(String channelId, String messageId, int embedIndex, String embedPatchJson) {
        Map<String, Object> patch = MessagePayload.parseObject(embedPatchJson, "embedPatchJson", 16_384);
        if (patch.isEmpty()) {
            throw new IllegalArgumentException("Provide at least one embed property to edit");
        }
        patch.forEach(MessageService::validateEmbedProperty);

        MessageChannel channel = getMessageChannelById(channelId);
        if (channel == null) {
            throw new IllegalArgumentException("Channel not found by channelId");
        }
        Message message = channel.retrieveMessageById(messageId).complete();
        requireBotAuthor(message);
        List<MessageEmbed> embeds = new ArrayList<>(message.getEmbeds());
        if (embedIndex < 0 || embedIndex >= embeds.size()) {
            throw new IllegalArgumentException("Embed index is outside the message's embed list");
        }
        if (embeds.stream().anyMatch(embed -> embed.getType() != EmbedType.RICH)) {
            throw new IllegalArgumentException("Messages containing link previews or other non-rich embeds "
                    + "cannot be edited without risking those embeds");
        }

        DataObject data = DataObject.fromJson(embeds.get(embedIndex).toData().toString());
        patch.forEach((key, value) -> {
            if (value == null) {
                data.remove(key);
            } else {
                data.put(key, value);
            }
        });
        if (data.isNull("title") && !data.isNull("url")) {
            throw new IllegalArgumentException("An embed URL requires a title. Clear url together with title.");
        }
        EmbedBuilder updated = EmbedBuilder.fromData(data);
        if (updated.isEmpty()) {
            throw new IllegalArgumentException("embedPatchJson would leave an empty embed");
        }
        int combinedLength = embeds.stream().mapToInt(MessageEmbed::getLength).sum()
                - embeds.get(embedIndex).getLength() + updated.length();
        if (combinedLength > MessageEmbed.EMBED_MAX_LENGTH_BOT) {
            throw new IllegalArgumentException("The combined embed text exceeds Discord's 6000-character limit");
        }
        embeds.set(embedIndex, updated.build());
        if (embeds.stream().map(MessageEmbed::getUrl).filter(url -> url != null).distinct().count()
                != embeds.stream().filter(embed -> embed.getUrl() != null).count()) {
            throw new IllegalArgumentException("Discord deduplicates embeds with the same URL");
        }
        Message edited = message.editMessageEmbeds(embeds).complete();
        return "Embed " + embedIndex + " edited. Message link: " + edited.getJumpUrl();
    }

    private void requireBotAuthor(Message message) {
        if (message == null) {
            throw new IllegalArgumentException("Message not found by messageId");
        }
        if (message.isWebhookMessage() || message.getAuthor().getIdLong() != jda.getSelfUser().getIdLong()) {
            throw new IllegalArgumentException("Only messages authored by this bot can be edited");
        }
    }

    private static void validateEmbedProperty(String key, Object value) {
        boolean valid = switch (key) {
            case "title", "description", "url" -> value == null || value instanceof String;
            case "timestamp" -> value == null || value instanceof String timestamp && isEmbedTimestamp(timestamp);
            case "color" -> value == null || value instanceof Integer rgb && rgb >= 0 && rgb <= 0xFFFFFF;
            case "author" -> value == null || isEmbedObject(value, Set.of("name"), Set.of("url", "icon_url"));
            case "footer" -> value == null || isEmbedObject(value, Set.of("text"), Set.of("icon_url"));
            case "image", "thumbnail" -> value == null || isEmbedObject(value, Set.of("url"), Set.of());
            case "fields" -> value == null || value instanceof List<?> fields
                    && fields.size() <= MessageEmbed.MAX_FIELD_AMOUNT
                    && fields.stream().allMatch(field -> isEmbedObject(field, Set.of("name", "value"), Set.of("inline")));
            default -> false;
        };
        if (!valid) {
            throw new IllegalArgumentException("Invalid or unsupported embed property: " + key);
        }
    }

    private static boolean isEmbedTimestamp(String timestamp) {
        try {
            OffsetDateTime.parse(timestamp);
            return true;
        } catch (DateTimeParseException error) {
            return false;
        }
    }

    private static boolean isEmbedObject(Object value, Set<String> required, Set<String> optional) {
        return value instanceof Map<?, ?> object && object.keySet().containsAll(required)
                && object.entrySet().stream().allMatch(entry -> {
                    Object key = entry.getKey();
                    if (!required.contains(key) && !optional.contains(key)) {
                        return false;
                    }
                    return "inline".equals(key) ? entry.getValue() instanceof Boolean
                            : entry.getValue() instanceof String;
                });
    }

    private static String omitBlank(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static void requirePayloadForFiles(String payloadJson, String filesJson) {
        if (filesJson != null && payloadJson == null) {
            throw new IllegalArgumentException("filesJson requires payloadJson");
        }
    }

    private DataObject createMessage(String channelId, String payloadJson, String filesJson) {
        Map<String, Object> payload = MessagePayload.parseObject(payloadJson, "payloadJson",
                McpAccessPolicy.MAX_MESSAGE_PAYLOAD_CHARACTERS);
        if (payload.get("message_reference") instanceof Map<?, ?> reference) {
            validateSendReference(reference);
        }
        DataObject created = messageAction(Route.Messages.SEND_MESSAGE.compile(channelId),
                MessagePayload.create(payload, filesJson)).complete();
        // An enforced nonce can return a previously created message.
        if (!channelId.equals(created.getString("channel_id"))) {
            throw new IllegalStateException("Discord returned a message in a different channel");
        }
        return created;
    }

    private void validateSendReference(Map<?, ?> reference) {
        Object type = reference.get("type");
        if (type != null && !"0".equals(type.toString())) {
            if (!"1".equals(type.toString())) {
                throw new IllegalArgumentException("message_reference type must be 0 (reply) or 1 (forward)");
            }
            if (!jda.getGatewayIntents().contains(GatewayIntent.MESSAGE_CONTENT)) {
                throw new IllegalArgumentException("Forwarding requires DISCORD_MCP_ENABLE_MESSAGE_CONTENT=true");
            }
            accessPolicy.requireForwardAccess();
        }
        if (reference.get("channel_id") != null) {
            String sourceId = DiscordSnowflake.canonicalize(reference.get("channel_id").toString());
            if (getMessageChannelById(sourceId) == null) {
                throw new IllegalArgumentException("The message reference must target a guild message channel");
            }
        }
    }

    private RestAction<DataObject> messageAction(Route.CompiledRoute route, RequestBody body) {
        // Use JDA's rate limiter for Discord payload fields and responses the pinned JDA version cannot model.
        return new RestActionImpl<>(jda, route, body, (response, request) -> response.getObject());
    }

    private DataObject messageReceipt(DataObject message) {
        DataObject receipt = DataObject.empty();
        MESSAGE_RECEIPT_FIELDS.forEach(field -> message.opt(field).ifPresent(value -> receipt.put(field, value)));
        if (!message.isNull("author")
                && jda.getSelfUser().getId().equals(message.getObject("author").getString("id", ""))) {
            OWN_MESSAGE_FIELDS.forEach(field -> message.opt(field).ifPresent(value -> receipt.put(field, value)));
        }
        return receipt;
    }

    private String sendAndPublish(NewsChannel announcement, String payloadJson, String filesJson, boolean fullMessage) {
        String channelId = announcement.getId();
        String guildId = announcement.getGuild().getId();
        DataObject created = createMessage(channelId, payloadJson, filesJson);
        String messageId = created.getString("id");
        DataObject publication = DataObject.empty();
        DataObject latest = created;
        try {
            if ((created.getLong("flags", 0) & Message.MessageFlag.CROSSPOSTED.getValue()) == 0) {
                latest = messageAction(Route.Messages.CROSSPOST_MESSAGE.compile(channelId, messageId), null)
                        .complete(false);
            }
            publication.put("status", "published");
        } catch (RateLimitedException error) {
            publication.put("status", "failed").put("error", "Discord is rate-limiting publication")
                    .put("retryAfterMillis", error.getRetryAfter());
        } catch (ErrorResponseException error) {
            if (error.getErrorResponse() == ErrorResponse.ALREADY_CROSSPOSTED) {
                latest.put("flags", latest.getLong("flags", 0) | Message.MessageFlag.CROSSPOSTED.getValue());
                publication.put("status", "published");
            } else {
                int status = error.getResponse() == null ? 0 : error.getResponse().code;
                publication.put("status", status >= 400 && status < 500 && status != 408 ? "failed" : "unknown")
                        .put("error", status > 0 ? "Discord returned HTTP " + status + " during publication"
                                : "Discord publication could not be confirmed");
            }
        } catch (RuntimeException error) {
            publication.put("status", "unknown").put("error", "Discord publication could not be confirmed");
        }
        DataObject result = DataObject.empty().put("messageId", messageId).put("channelId", channelId)
                .put("jumpUrl", "https://discord.com/channels/" + guildId + "/" + channelId + "/" + messageId)
                .put("content", created.getString("content", "")).put("flags", latest.getLong("flags", 0))
                .put("publication", publication);
        if (fullMessage) {
            result.put("message", messageReceipt(latest));
        }
        return result.toString();
    }

    /**
     * Publishes (crossposts) a message in an announcement channel to every server following it.
     *
     * <p>Discord only publishes from announcement channels: not from text channels, and not from
     * threads, including threads inside an announcement channel. Publishing cannot be undone.
     *
     * <p>JDA's {@code crosspost()} returns an already-completed action, without calling Discord,
     * when the message already carries the CROSSPOSTED flag. That would read as a fresh publish, so
     * the flag is checked first and the caller is told the truth. The call uses
     * {@code complete(false)}: Discord allows roughly ten publishes per channel per hour, and
     * waiting out that limit would outlast the MCP client's tool timeout, so a rate limit is
     * reported with its retry time instead.
     *
     * @param channelId The ID of the announcement channel containing the message.
     * @param messageId The ID of the message to publish.
     * @return A confirmation, or an "already published" note, with a link to the message.
     */
    @Tool(name = "publish_message", description = "Publish (crosspost) an existing message in an "
            + "announcement channel to every server that follows the channel. Only announcement "
            + "channels can publish; threads cannot. A message that is already published is reported as such. "
            + "Publishing cannot be undone.")
    public String publishMessage(@ToolParam(description = "Discord announcement channel ID") String channelId,
                                 @ToolParam(description = "ID of the message to publish") String messageId) {
        if (channelId == null || channelId.isBlank()) {
            throw new IllegalArgumentException("channelId cannot be null");
        }
        if (messageId == null || messageId.isBlank()) {
            throw new IllegalArgumentException("messageId cannot be null");
        }

        NewsChannel channel = jda.getNewsChannelById(channelId);
        if (channel == null) {
            throw new IllegalArgumentException("Channel not found or is not an announcement channel");
        }
        Message message = channel.retrieveMessageById(messageId).complete();
        if (message == null) {
            throw new IllegalArgumentException("Message not found by messageId");
        }
        if (message.getFlags().contains(Message.MessageFlag.CROSSPOSTED)) {
            return "Message was already published. Message link: " + message.getJumpUrl();
        }
        Message published;
        try {
            published = message.crosspost().complete(false);
        } catch (RateLimitedException e) {
            throw new IllegalStateException("Discord is rate-limiting publishing in this channel; "
                    + retryPhrase(e.getRetryAfter()));
        }
        return "Message published to following servers. Message link: " + published.getJumpUrl();
    }

    private static String retryPhrase(long retryAfterMillis) {
        long seconds = Math.max(1L, (retryAfterMillis + 999L) / 1000L);
        if (seconds < 120L) {
            return "retry in about " + seconds + (seconds == 1L ? " second" : " seconds");
        }
        return "retry in about " + ((seconds + 59L) / 60L) + " minutes";
    }

    private boolean isMessageContentAvailable(Message message, String rawContent) {
        if (!rawContent.isEmpty()
                || jda.getGatewayIntents().contains(GatewayIntent.MESSAGE_CONTENT)) {
            return true;
        }
        User selfUser = jda.getSelfUser();
        User author = message.getAuthor();
        return selfUser != null && author != null && selfUser.getId().equals(author.getId());
    }

    /**
     * Deletes a message from a specified Discord channel.
     *
     * @param channelId The ID of the channel containing the message.
     * @param messageId The ID of the message to be deleted.
     * @return A confirmation message indicating the message was deleted successfully.
     */
    @Tool(name = "delete_message", description = "Delete a message from a specific channel")
    public String deleteMessage(@ToolParam(description = "Discord channel ID") String channelId,
                                @ToolParam(description = "Specific message ID") String messageId) {
        if (channelId == null || channelId.isEmpty()) {
            throw new IllegalArgumentException("channelId cannot be null");
        }
        if (messageId == null || messageId.isEmpty()) {
            throw new IllegalArgumentException("messageId cannot be null");
        }

        MessageChannel channel = getMessageChannelById(channelId);
        if (channel == null) {
            throw new IllegalArgumentException("Channel not found by channelId");
        }
        Message messageById = channel.retrieveMessageById(messageId).complete();
        if (messageById == null) {
            throw new IllegalArgumentException("Message not found by messageId");
        }
        messageById.delete().complete();
        return "Message deleted successfully";
    }

    /**
     * Reads message history from a specified Discord channel.
     *
     * @param channelId The ID of the channel from which to read messages.
     * @param count     Optional number of messages to retrieve (default is 100, max is 100).
     * @param before    Optional message ID to fetch messages before this message.
     * @param after     Optional message ID to fetch messages after this message.
     * @param around    Optional message ID to fetch messages around this message.
     * @return A formatted string containing the retrieved messages.
     */
    @Tool(name = "read_messages", description = "Read message history from a specific channel, optionally paginated with before/after/around; absent or unavailable text is labeled rather than shown as blank")
    public String readMessages(@ToolParam(description = "Discord channel ID") String channelId,
                               @ToolParam(description = "Number of messages to retrieve (1-100)", required = false) String count,
                               @ToolParam(description = "Message ID to fetch messages before this message", required = false) String before,
                               @ToolParam(description = "Message ID to fetch messages after this message", required = false) String after,
                               @ToolParam(description = "Message ID to fetch messages around this message", required = false) String around) {
        if (channelId == null || channelId.isEmpty()) {
            throw new IllegalArgumentException("channelId cannot be null");
        }
        int limit = parseMessageLimit(count);
        validateCursorParameters(before, after, around);

        MessageChannel channel = getMessageChannelById(channelId);
        if (channel == null) {
            throw new IllegalArgumentException("Channel not found by channelId");
        }
        List<Message> messages;
        if (isProvided(before)) {
            messages = channel.getHistoryBefore(before, limit).complete().getRetrievedHistory();
        } else if (isProvided(after)) {
            messages = channel.getHistoryAfter(after, limit).complete().getRetrievedHistory();
        } else if (isProvided(around)) {
            messages = channel.getHistoryAround(around, limit).complete().getRetrievedHistory();
        } else {
            messages = channel.getHistory().retrievePast(limit).complete();
        }
        List<String> formatedMessages = formatMessages(messages);
        return "**Retrieved " + messages.size() + " messages:** \n" + String.join("\n", formatedMessages);
    }

    private int parseMessageLimit(String count) {
        if (count == null || count.isBlank()) {
            return 100;
        }

        int limit;
        try {
            limit = Integer.parseInt(count);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("count must be an integer between 1 and 100");
        }

        if (limit < 1 || limit > 100) {
            throw new IllegalArgumentException("count must be between 1 and 100");
        }
        return limit;
    }

    private void validateCursorParameters(String before, String after, String around) {
        if (before != null && before.isBlank()) {
            throw new IllegalArgumentException("before cannot be blank");
        }
        if (after != null && after.isBlank()) {
            throw new IllegalArgumentException("after cannot be blank");
        }
        if (around != null && around.isBlank()) {
            throw new IllegalArgumentException("around cannot be blank");
        }

        int providedCursors = (isProvided(before) ? 1 : 0)
                + (isProvided(after) ? 1 : 0)
                + (isProvided(around) ? 1 : 0);
        if (providedCursors > 1) {
            throw new IllegalArgumentException("before, after, and around are mutually exclusive; provide only one");
        }
    }

    private boolean isProvided(String value) {
        return value != null && !value.isBlank();
    }

    /**
     * Searches the most recent messages of a channel or thread for a piece of text.
     * Discord offers no bot-accessible per-channel search, so this scans the history newest to oldest,
     * 100 messages per request, up to {@code maxMessages}.
     *
     * @param channelId   The ID of the channel or thread to search in.
     * @param searchText  The text to search for (case-insensitive, matched against the displayed message content).
     * @param maxMessages Optional maximum number of recent messages to scan (1-1000, default 500).
     * @return A formatted string with the matching messages and how many messages were scanned.
     */
    @Tool(name = "search_messages", description = "Search the most recent messages of a channel or thread for text (case-insensitive). Scans up to maxMessages messages from newest to oldest (default 500, max 1000); it is not a server-side search. Costs up to 11 history requests; prefer a smaller maxMessages when possible")
    public String searchMessages(@ToolParam(description = "Discord channel or thread ID") String channelId,
                                 @ToolParam(description = "Text to search for (case-insensitive)") String searchText,
                                 @ToolParam(description = "Maximum number of recent messages to scan (1-1000, default 500)", required = false) String maxMessages) {
        if (channelId == null || channelId.isEmpty()) {
            throw new IllegalArgumentException("channelId cannot be null");
        }
        if (searchText == null || searchText.isBlank()) {
            throw new IllegalArgumentException("searchText cannot be null");
        }
        int maxToScan = parseScanLimit(maxMessages);

        MessageChannel channel = getMessageChannelById(channelId);
        if (channel == null) {
            throw new IllegalArgumentException("Channel not found by channelId");
        }

        String needle = searchText.toLowerCase(Locale.ROOT);
        MessageHistory history = channel.getHistory();
        List<Message> matches = new ArrayList<>();
        int scanned = 0;
        int unavailable = 0;
        boolean reachedStart = false;
        while (scanned < maxToScan) {
            // Each retrievePast call continues from the oldest message retrieved so far.
            List<Message> batch = history.retrievePast(Math.min(100, maxToScan - scanned)).complete();
            if (batch.isEmpty()) {
                reachedStart = true;
                break;
            }
            for (Message m : batch) {
                if (!isMessageContentAvailable(m, m.getContentRaw())) {
                    unavailable++;
                    continue;
                }
                if (m.getContentDisplay().toLowerCase(Locale.ROOT).contains(needle)) {
                    matches.add(m);
                }
            }
            scanned += batch.size();
        }
        // The limit was hit exactly: probe one more message to tell whether anything older exists.
        if (!reachedStart) {
            reachedStart = history.retrievePast(1).complete().isEmpty();
        }

        String coverage = reachedStart
                ? "the whole history was scanned"
                : "older messages were not scanned";
        if (unavailable > 0) {
            coverage += "; content unavailable for " + unavailable + " scanned message(s)";
        }
        if (matches.isEmpty()) {
            return String.format("No messages found containing \"%s\" (scanned %d messages, %s).",
                    searchText, scanned, coverage);
        }
        return String.format("**Found %d messages containing \"%s\" (scanned %d messages, %s):**\n%s",
                matches.size(), searchText, scanned, coverage, formatScanResults(matches));
    }

    private String formatScanResults(List<Message> matches) {
        String output = String.join("\n", formatMessages(matches.subList(0, Math.min(100, matches.size()))));
        return matches.size() > 100
                ? output + "\nShowing first 100 of " + matches.size() + " matches."
                : output;
    }

    private int parseScanLimit(String maxMessages) {
        if (maxMessages == null || maxMessages.isBlank()) {
            return 500;
        }

        int limit;
        try {
            limit = Integer.parseInt(maxMessages.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("maxMessages must be an integer between 1 and 1000");
        }

        if (limit < 1 || limit > 1000) {
            throw new IllegalArgumentException("maxMessages must be between 1 and 1000");
        }
        return limit;
    }

    /**
     * Adds a reaction (emoji) to a specific message in a Discord channel.
     *
     * @param channelId The ID of the channel containing the message.
     * @param messageId The ID of the message to which the reaction will be added.
     * @param emoji     The emoji to add as a reaction (can be a Unicode character or a custom emoji string).
     * @return A confirmation message with a link to the message that was reacted to.
     */
    @Tool(name = "add_reaction", description = "Add a reaction (emoji) to a specific message")
    public String addReaction(@ToolParam(description = "Discord channel ID") String channelId,
                              @ToolParam(description = "Discord message ID") String messageId,
                              @ToolParam(description = "Emoji (Unicode or string)") String emoji) {
        if (channelId == null || channelId.isEmpty()) {
            throw new IllegalArgumentException("channelId cannot be null");
        }
        if (messageId == null || messageId.isEmpty()) {
            throw new IllegalArgumentException("messageId cannot be null");
        }
        if (emoji == null || emoji.isEmpty()) {
            throw new IllegalArgumentException("emoji cannot be null");
        }

        MessageChannel channel = getMessageChannelById(channelId);
        if (channel == null) {
            throw new IllegalArgumentException("Channel not found by channelId");
        }
        Message message = channel.retrieveMessageById(messageId).complete();
        if (message == null) {
            throw new IllegalArgumentException("Message not found by messageId");
        }
        message.addReaction(Emoji.fromUnicode(emoji)).complete();
        return "Added reaction successfully. Message link: " + message.getJumpUrl();
    }

    /**
     * Removes a specified reaction (emoji) from a message in a Discord channel.
     *
     * @param channelId The ID of the channel containing the message.
     * @param messageId The ID of the message from which the reaction will be removed.
     * @param emoji     The emoji to remove from the message (can be a Unicode character or a custom emoji string).
     * @return A confirmation message with a link to the message.
     */
    @Tool(name = "remove_reaction", description = "Remove a specified reaction (emoji) from a message")
    public String removeReaction(@ToolParam(description = "Discord channel ID") String channelId,
                                 @ToolParam(description = "Discord message ID") String messageId,
                                 @ToolParam(description = "Emoji (Unicode or string)") String emoji) {
        if (channelId == null || channelId.isEmpty()) {
            throw new IllegalArgumentException("channelId cannot be null");
        }
        if (messageId == null || messageId.isEmpty()) {
            throw new IllegalArgumentException("messageId cannot be null");
        }
        if (emoji == null || emoji.isEmpty()) {
            throw new IllegalArgumentException("emoji cannot be null");
        }

        MessageChannel channel = getMessageChannelById(channelId);
        if (channel == null) {
            throw new IllegalArgumentException("Channel not found by channelId");
        }
        Message message = channel.retrieveMessageById(messageId).complete();
        if (message == null) {
            throw new IllegalArgumentException("Message not found by messageId");
        }
        message.removeReaction(Emoji.fromUnicode(emoji)).complete();
        return "Removed reaction successfully. Message link: " + message.getJumpUrl();
    }

    /**
     * Retrieves attachment metadata from a specific message in a Discord channel.
     *
     * @param channelId    The ID of the channel containing the message.
     * @param messageId    The ID of the message to retrieve attachments from.
     * @param attachmentId Optional ID of a specific attachment (if omitted, returns all).
     * @return A formatted string containing attachment metadata.
     */
    @Tool(name = "get_attachment", description = "Get attachment metadata (filename, size, content type, URLs) from a specific message. Returns info only, does not download files.")
    public String getAttachment(@ToolParam(description = "Discord channel ID") String channelId,
                                @ToolParam(description = "Discord message ID") String messageId,
                                @ToolParam(description = "Specific attachment ID (omit to get all attachments)", required = false) String attachmentId) {
        if (channelId == null || channelId.isEmpty()) {
            throw new IllegalArgumentException("channelId cannot be null");
        }
        if (messageId == null || messageId.isEmpty()) {
            throw new IllegalArgumentException("messageId cannot be null");
        }

        MessageChannel channel = getMessageChannelById(channelId);
        if (channel == null) {
            throw new IllegalArgumentException("Channel not found by channelId");
        }
        Message message = channel.retrieveMessageById(messageId).complete();
        if (message == null) {
            throw new IllegalArgumentException("Message not found by messageId");
        }

        List<Message.Attachment> attachments = message.getAttachments();
        if (attachments.isEmpty()) {
            return "This message has no attachments.";
        }

        if (attachmentId != null && !attachmentId.isEmpty()) {
            Message.Attachment attachment = attachments.stream()
                    .filter(a -> a.getId().equals(attachmentId))
                    .findFirst()
                    .orElse(null);
            if (attachment == null) {
                throw new IllegalArgumentException("Attachment not found by attachmentId");
            }
            return formatAttachmentDetail(attachment);
        }

        StringBuilder sb = new StringBuilder();
        sb.append("**Found ").append(attachments.size()).append(" attachment(s):**\n");
        for (Message.Attachment attachment : attachments) {
            sb.append(formatAttachmentDetail(attachment)).append("\n");
        }
        return sb.toString().trim();
    }

    /**
     * Downloads a message's attachments into the allowed file directory.
     *
     * <p>Deliberately takes IDs rather than a URL. The URLs are resolved here, from Discord,
     * so this is not a general fetch-anything-to-disk tool and cannot be pointed at the host's
     * private network. It also sidesteps the reason a caller would want one: Discord CDN links
     * are signed and expire, so a URL copied out of an earlier tool result is usually dead by
     * the time anyone tries to use it. Re-resolving from the message is always fresh.
     *
     * @param channelId    The ID of the channel containing the message.
     * @param messageId    The ID of the message to download attachments from.
     * @param attachmentId Optional ID of a specific attachment (if omitted, downloads all).
     * @return A formatted list of the saved file paths.
     */
    @Tool(name = "download_attachment", description = "Download a message's attachments to the server's download directory (DISCORD_MCP_DOWNLOAD_ROOT) and return the saved paths. Use get_attachment instead if you only need metadata. Max 50MB per file, 100MB per call.")
    public String downloadAttachment(@ToolParam(description = "Discord channel ID") String channelId,
                                     @ToolParam(description = "Discord message ID") String messageId,
                                     @ToolParam(description = "Specific attachment ID (omit to download all)", required = false) String attachmentId) {
        if (channelId == null || channelId.isEmpty()) {
            throw new IllegalArgumentException("channelId cannot be null");
        }
        if (messageId == null || messageId.isEmpty()) {
            throw new IllegalArgumentException("messageId cannot be null");
        }

        // Resolve the root before spending any network calls, so a misconfigured
        // root fails immediately instead of after downloading 50 MB.
        Path root = allowedDownloadRoot();

        MessageChannel channel = getMessageChannelById(channelId);
        if (channel == null) {
            throw new IllegalArgumentException("Channel not found by channelId");
        }
        Message message = channel.retrieveMessageById(messageId).complete();
        if (message == null) {
            throw new IllegalArgumentException("Message not found by messageId");
        }

        List<Message.Attachment> attachments = message.getAttachments();
        if (attachments.isEmpty()) {
            return "This message has no attachments.";
        }
        if (attachmentId != null && !attachmentId.isEmpty()) {
            attachments = attachments.stream()
                    .filter(a -> a.getId().equals(attachmentId))
                    .toList();
            if (attachments.isEmpty()) {
                throw new IllegalArgumentException("Attachment not found by attachmentId");
            }
        }

        assertWithinDownloadLimits(attachments);

        // Per-attachment failures are collected rather than thrown. Throwing on the second of
        // three would abandon the first: already committed to disk, and its path lost with the
        // stack — the same partial-result problem the size preflight exists to avoid, just moved
        // later. Reporting both halves is safe to act on because writes are keyed by attachment
        // ID, so retrying the call rewrites the same paths instead of accumulating duplicates.
        StringBuilder saved = new StringBuilder();
        StringBuilder failed = new StringBuilder();
        int savedCount = 0;
        // Bytes *attempted*, not bytes kept. Counting only what was kept cannot bound anything:
        // the guard rejects an over-allowance body by throwing, so a rejected fetch consumed the
        // wire and left the running total untouched, and the next attachment would be handed the
        // same allowance again. Ten attachments understating their size would each pull the
        // per-file cap before being rejected — the half-gigabyte call this budget exists to rule
        // out. Charging the allowance for a rejection is what makes the budget a real ceiling.
        long attempted = 0;
        int index = 0;
        for (Message.Attachment attachment : attachments) {
            index++;
            long remainingBudget = MAX_DOWNLOAD_BUDGET_BYTES - attempted;
            if (remainingBudget <= 0) {
                // Checked before computing an allowance, so the guard is never called with zero
                // — that would fail with its generic "exceeds the maximum allowed size", which
                // blames the file when the call budget is what ran out.
                failed.append("- ").append(attachments.size() - index + 1)
                        // FileSizes here too. This was the one size left in the method spelled by
                        // integer division, and it re-arms "0 MB" the moment the constant stops
                        // being a whole number of megabytes.
                        .append(" further attachment(s): not attempted, the call's ")
                        .append(FileSizes.format(MAX_DOWNLOAD_BUDGET_BYTES))
                        .append(" total was already spent.\n");
                break;
            }
            int allowance = (int) Math.min(MAX_DOWNLOAD_FILE_BYTES, remainingBudget);
            try {
                byte[] bytes = RemoteFetchGuard.fetch(attachment.getUrl(), allowance, "attachment");
                attempted += bytes.length;
                Path path = writeIntoAllowedRoot(root, attachment.getId(), attachment.getFileName(), bytes);
                saved.append("- `").append(path).append("` (").append(FileSizes.format(bytes.length)).append(")\n");
                savedCount++;
            } catch (RemoteFetchGuard.TooLargeException e) {
                // The body was read up to the allowance before being rejected, so that bandwidth
                // is spent whether or not anything reached disk. Say which limit bound it: the
                // per-file cap and "the rest of this call's budget" are different problems with
                // different fixes, and the guard's own message cannot tell them apart.
                attempted += allowance;
                failed.append("- `").append(attachment.getFileName()).append("` (ID ")
                        .append(attachment.getId()).append("): body exceeded the ")
                        // FileSizes, not integer MB: the remainder of a budget is routinely under
                        // a megabyte, and "exceeded the 0 MB allowed for it" reads as a bug.
                        .append(FileSizes.format(allowance)).append(" allowed for it")
                        .append(allowance < MAX_DOWNLOAD_FILE_BYTES
                                ? " — all that was left of this call's budget. Fetch it on its own."
                                : ", the per-file limit. Its reported size understated the body.")
                        .append("\n");
            } catch (RemoteFetchGuard.TransferFailedException e) {
                // A transfer that died partway still cost what had already arrived. Without this
                // the counter never moves for a mid-transfer reset, and ten of them pull most of
                // the per-file cap each while the budget reads as untouched.
                attempted += e.bytesConsumed();
                failed.append("- `").append(attachment.getFileName()).append("` (ID ")
                        .append(attachment.getId()).append("): transfer failed after ")
                        .append(FileSizes.format(e.bytesConsumed())).append(".\n");
            } catch (RuntimeException e) {
                // Everything else — unreachable host, 404, refused scheme — failed before any
                // body arrived, so it does not charge the budget. Charging these would let a
                // couple of 404s cut a call short over failures that cost nothing.
                failed.append("- `").append(attachment.getFileName()).append("` (ID ")
                        .append(attachment.getId()).append("): ").append(reasonOf(e)).append("\n");
            }
        }

        if (savedCount == 0) {
            throw new IllegalArgumentException("No attachments were downloaded.\n" + failed.toString().trim());
        }

        StringBuilder result = new StringBuilder();
        result.append("**Downloaded ").append(savedCount).append(" of ").append(attachments.size())
                .append(" attachment(s) to ").append(root).append(":**\n").append(saved);
        if (failed.length() > 0) {
            result.append("\n**Failed, and not saved. Re-running is safe — it overwrites in place ")
                    .append("rather than duplicating:**\n").append(failed);
        }
        return result.toString().trim();
    }

    /**
     * Rejects an oversized set before the first byte is fetched.
     *
     * <p>Checking after each download would still be correct, but it fails in the worst possible
     * place: the offending file is already in the heap, its siblings are already on disk, and the
     * caller gets an exception instead of the paths — so the files it did write are left in the
     * root unmentioned, for a tool whose entire contract is returning where things landed.
     * {@code getSize()} is metadata already carried on the message, so this costs no network call.
     */
    private void assertWithinDownloadLimits(List<Message.Attachment> attachments) {
        long total = 0;
        for (Message.Attachment attachment : attachments) {
            long size = attachment.getSize();
            if (size > MAX_DOWNLOAD_FILE_BYTES) {
                // The limit through FileSizes too, not integer division: one sentence quoting a
                // size and a limit should not spell them two different ways, and the division
                // that produced "0 MB" for a sub-megabyte ceiling is the bug FileSizes exists for.
                throw new IllegalArgumentException(String.format(
                        "Attachment `%s` (ID %s) is %s, over the %s per-file download limit.",
                        attachment.getFileName(), attachment.getId(), FileSizes.format(size),
                        FileSizes.format(MAX_DOWNLOAD_FILE_BYTES)));
            }
            total += size;
        }
        if (total > MAX_DOWNLOAD_BUDGET_BYTES) {
            throw new IllegalArgumentException(String.format(
                    "The %d attachments total %s, over the %s per-call download limit. "
                            + "Pass attachmentId to fetch them one at a time.",
                    attachments.size(), FileSizes.format(total),
                    FileSizes.format(MAX_DOWNLOAD_BUDGET_BYTES)));
        }
    }

    /**
     * Per-file download ceiling.
     *
     * <p>Not {@link #MAX_UPLOAD_BYTES}: that one is Discord's limit on what a standard bot may
     * <i>send</i>, and inbound attachments are not bound by it — a Nitro user or a boosted guild
     * can exceed it. Reusing it would tie the download limit to a send-side ceiling that moves
     * with the guild's boost level, and would have rejected such a file with the guard's
     * generic size message, naming neither the file nor the real reason.
     */
    private static final int MAX_DOWNLOAD_FILE_BYTES = 50 * 1024 * 1024;

    // One message can carry ten attachments, so the per-file cap alone would allow half a
    // gigabyte from a single call. Kept at twice the per-file cap so a normal multi-image
    // post still goes through in one call while a pathological one does not.
    private static final long MAX_DOWNLOAD_BUDGET_BYTES = 2L * MAX_DOWNLOAD_FILE_BYTES;

    /**
     * Writes one attachment into the allowed root under a name derived from Discord's.
     *
     * <p>The filename comes from whoever uploaded the file, so it is untrusted: it is reduced to
     * a single path component here rather than resolved, because {@code root.resolve("../x")}
     * happily escapes. The {@code <attachmentId>-} prefix makes names collision-free <i>across</i>
     * attachments; the same attachment fetched twice overwrites its own file.
     *
     * <p>Written to a temporary file and moved into place rather than written directly. Three
     * things fall out of that: an interrupted or failing write cannot destroy an already-archived
     * copy or leave a truncated one, {@code rename(2)} replaces a symlink at the target rather
     * than following it, and two concurrent calls for the same attachment cannot collide — the
     * HTTP profile is a shared singleton, so that is reachable.
     *
     * @param root the already-validated download root; taken as a parameter so tests can supply
     *             one, which means the confinement below is only as strong as what the single
     *             caller passes. Any second caller must pass {@link #allowedDownloadRoot()} too.
     */
    // Package-private so tests can exercise the untrusted-filename cases without a live message.
    Path writeIntoAllowedRoot(Path root, String attachmentId, String fileName, byte[] bytes) {
        Path target = root.resolve(attachmentId + "-" + sanitizeFileName(fileName));
        if (!target.getParent().equals(root)) {
            // Not merely a backstop for sanitizeFileName: attachmentId is interpolated straight
            // in, unsanitized. It is a Discord snowflake today, so it cannot contain a separator
            // — this check is what makes that an assumption the code verifies rather than one it
            // relies on, and it matters most for the second caller the javadoc above anticipates.
            throw new IllegalArgumentException("Refusing to write outside the allowed directory");
        }
        Path temporary = null;
        try {
            temporary = Files.createTempFile(root, ".download-", ".part");
            Files.write(temporary, bytes, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            relaxTempFileMode(temporary);
            try {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                // Not just AtomicMoveNotSupportedException. Under the ATOMIC_MOVE contract the
                // other options are "ignored" and replacing an existing target is left
                // provider-specific, so a provider may refuse with a plain IOException instead.
                // The default providers all replace — verified on Windows, where the concern is
                // usually raised — so this path is unreachable in practice, but it is the only
                // path that can lose an archived file, which is reason enough to make it safe.
                replaceWithoutAtomicMove(root, temporary, target);
            }
            temporary = null;
        } catch (IOException e) {
            throw new IllegalArgumentException("Failed to save attachment: " + e.getMessage());
        } finally {
            // Best effort. A leftover .part file is inert and better than masking the real
            // failure being thrown above.
            deleteQuietly(temporary);
        }
        return target;
    }

    /**
     * Replaces {@code target} without {@code ATOMIC_MOVE}, without risking the file already there.
     *
     * <p>A plain {@code REPLACE_EXISTING} move deletes the target first and then leaves source and
     * target in an undefined state if it fails partway — so the one path that exists to preserve an
     * archived copy could destroy it. The existing file is moved aside first and put back if the
     * replacement does not land, which makes the method's guarantee hold on a provider that refuses
     * atomic moves as well as on the ones that do not.
     */
    private static void replaceWithoutAtomicMove(Path root, Path temporary, Path target) throws IOException {
        Path rescued = null;
        // Only a regular file or a symlink is worth rescuing — those are the shapes this tool
        // writes, so those are the ones that can be a previous download. Anything else at that
        // path was not put there by us and is not ours to move aside; let the replace below fail
        // against it, which is what a directory sitting on the target name should do.
        if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(target)) {
            // A unique name per invocation, not "<target>.replaced". Two concurrent calls for
            // the same attachment would otherwise share one rescue path, and the second could
            // delete the copy the first is still relying on to restore — turning a safety net
            // into the way the file disappears. createTempFile then delete leaves the name
            // reserved to this call; the window is inside our own root and harmless.
            rescued = Files.createTempFile(root, ".replaced-", ".bak");
            Files.delete(rescued);
            Files.move(target, rescued, StandardCopyOption.REPLACE_EXISTING);
        }
        try {
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            if (rescued != null && !Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    Files.move(rescued, target);
                } catch (IOException restoreFailed) {
                    // Say where it went rather than let it look like the file simply vanished.
                    e.addSuppressed(new IOException(
                            "the previous copy could not be restored and is at " + rescued, restoreFailed));
                }
            }
            throw e;
        }
        if (rescued != null) {
            try {
                Files.deleteIfExists(rescued);
            } catch (IOException cleanupFailed) {
                // The replacement already landed. Failing the call now would report a successful
                // write as a failure and invite a retry that has nothing left to fix.
            }
        }
    }

    /**
     * Widens a temp file from {@code createTempFile}'s owner-only mode to {@code rw-r-----}.
     *
     * <p>{@link Files#createTempFile} deliberately creates 0600, which a direct write would not
     * have. Left alone, every saved attachment would be readable only by the service account —
     * and there is no directory-level arrangement that fixes that after the fact. Directory
     * ownership governs the entry, not the file's contents, and a POSIX default ACL is masked by
     * the mode the file was created with, so 0600 defeats that too. The only ways out are running
     * both components as one user or giving the file a group.
     *
     * <p>Group-readable rather than world-readable: it makes the shared-group deployment work
     * (a setgid download directory gives saved files its group) without publishing Discord
     * attachments to every account on the host. Silently skipped on filesystems without POSIX
     * permissions, where 0600 was never the behaviour anyway.
     */
    private static void relaxTempFileMode(Path temporary) {
        if (!temporary.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            return;
        }
        try {
            Files.setPosixFilePermissions(temporary, PosixFilePermissions.fromString("rw-r-----"));
        } catch (IOException | UnsupportedOperationException e) {
            // The download is still correct at 0600; a consumer that cannot read it is a
            // deployment problem to surface there, not a reason to fail the write here.
        }
    }

    /**
     * A reportable reason for a failure.
     *
     * <p>{@code getMessage()} is null for some RuntimeExceptions, and a literal "null" in text the
     * model reads and acts on is worse than a vague noun.
     */
    private static String reasonOf(RuntimeException e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }

    static String sanitizeFileName(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            return "attachment";
        }
        // Allowlist, not a blocklist of separators: this has to hold on both POSIX and
        // Windows, where '\' and ':' are separators too. Letters and digits are matched by
        // Unicode category rather than by ASCII range, so `résumé.pdf` and `写真.png` survive
        // as themselves instead of arriving as `r_sum_.pdf` and `__.png`. That is safe because
        // no separator, control character or bidi override is a letter or a digit, and because
        // the caller independently verifies the resolved target is a direct child of the root.
        StringBuilder sb = new StringBuilder(fileName.length());
        fileName.codePoints().forEach(cp -> {
            if (Character.isLetterOrDigit(cp) || cp == '.' || cp == '_' || cp == '-') {
                sb.appendCodePoint(cp);
            } else {
                sb.append('_');
            }
        });
        // A leading dot would produce a hidden file; a name of only dots would resolve
        // to the directory itself.
        String cleaned = sb.toString().replaceAll("^\\.+", "");
        if (cleaned.isBlank()) {
            return "attachment";
        }
        cleaned = truncateToBytes(cleaned, MAX_NAME_BYTES);
        if (cleaned.isBlank()) {
            return "attachment";
        }
        // Windows reserves these regardless of extension, and opening `CON.png` there does
        // something other than open a file. Harmless today because callers prefix an
        // attachment ID — but the truncation comment above promises not to rely on that, and
        // a promise that holds for one hazard and not another is worse than no promise.
        return WINDOWS_DEVICE_NAMES.matcher(cleaned).matches() ? "_" + cleaned : cleaned;
    }

    private static final java.util.regex.Pattern WINDOWS_DEVICE_NAMES = java.util.regex.Pattern.compile(
            "(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(\\..*)?");

    /**
     * Byte budget for the sanitized part of a saved filename.
     *
     * <p>Bytes, not characters. {@code NAME_MAX} is 255 <i>bytes</i> on ext4, and one CJK
     * character is three of them — so a 120-character limit permits a 360-byte name, which
     * {@code createTempFile} accepts (its own name is short) and the rename then rejects with
     * {@code ENAMETOOLONG}. That combination only became reachable when this method started
     * preserving non-ASCII names, and it would have failed a perfectly ordinary upload.
     *
     * <p>200 leaves room for the caller's {@code <snowflake>-} prefix, which is 20 bytes, and
     * keeps the total comfortably inside 255 without depending on that prefix's exact length.
     */
    private static final int MAX_NAME_BYTES = 200;

    /**
     * Trims to a UTF-8 byte budget from the front, never splitting a character.
     *
     * <p>Keeps the tail because that is where the extension is, then re-strips leading dots and
     * dashes: cutting mid-name can expose a new one, and the result should not depend on callers
     * prefixing an attachment ID even though they do.
     */
    private static String truncateToBytes(String value, int maxBytes) {
        if (value.getBytes(StandardCharsets.UTF_8).length <= maxBytes) {
            return value;
        }
        int[] codePoints = value.codePoints().toArray();
        int bytes = 0;
        int start = codePoints.length;
        while (start > 0) {
            int width = new String(Character.toChars(codePoints[start - 1])).getBytes(StandardCharsets.UTF_8).length;
            if (bytes + width > maxBytes) {
                break;
            }
            bytes += width;
            start--;
        }
        return new String(codePoints, start, codePoints.length - start).replaceAll("^[.\\-]+", "");
    }

    private String formatAttachmentDetail(Message.Attachment attachment) {
        return String.format(
                "- %s\n  Proxy URL: %s",
                formatAttachmentSummary(attachment),
                attachment.getProxyUrl()
        );
    }

    private String formatAttachmentSummary(Message.Attachment attachment) {
        return String.format(
                "(Attachment ID: %s) `%s` (%s, %s) URL: %s",
                attachment.getId(),
                attachment.getFileName(),
                FileSizes.format(attachment.getSize()),
                attachment.getContentType() != null ? attachment.getContentType() : "unknown",
                attachment.getUrl()
        );
    }

    /**
     * Retrieves a single message by ID, in the same format as {@code read_messages}.
     * If the message is a reply, the message it replies to is included as well.
     *
     * @param channelId The ID of the channel or thread containing the message.
     * @param messageId The ID of the message to retrieve.
     * @return A formatted string with the message, its jump URL and, for replies, the replied-to message.
     */
    @Tool(name = "get_message", description = "Get a single message by ID, in the same format as read_messages. If the message is a reply, the message it replies to is included. Raw content is included when display formatting changes it; unavailable content is labeled")
    public String getMessage(@ToolParam(description = "Discord channel or thread ID") String channelId,
                             @ToolParam(description = "Discord message ID") String messageId) {
        if (channelId == null || channelId.isEmpty()) {
            throw new IllegalArgumentException("channelId cannot be null");
        }
        if (messageId == null || messageId.isEmpty()) {
            throw new IllegalArgumentException("messageId cannot be null");
        }

        MessageChannel channel = getMessageChannelById(channelId);
        if (channel == null) {
            throw new IllegalArgumentException("Channel not found by channelId");
        }
        Message message = channel.retrieveMessageById(messageId).complete();
        if (message == null) {
            throw new IllegalArgumentException("Message not found by messageId");
        }

        StringBuilder sb = new StringBuilder(formatMessages(List.of(message)).get(0));
        sb.append("\n  Jump URL: ").append(message.getJumpUrl());
        if (message.getTimeEdited() != null) {
            sb.append("\n  Edited: ").append(message.getTimeEdited());
        }
        String rawContent = message.getContentRaw();
        if (isMessageContentAvailable(message, rawContent)
                && !rawContent.equals(message.getContentDisplay())) {
            // Display content resolves mentions, so retain raw text for exact write readback.
            sb.append("\n  Raw content: ").append(formattedContent(rawContent));
        }

        String repliedToId = getRepliedToMessageId(message);
        if (repliedToId != null) {
            Message referenced = message.getReferencedMessage();
            if (referenced != null) {
                sb.append("\n  Replying to: ").append(formatMessages(List.of(referenced)).get(0));
            } else {
                sb.append("\n  Replying to message ").append(repliedToId)
                        .append(" (not available, it may have been deleted)");
            }
        }
        return sb.toString();
    }

    /**
     * Finds the replies to a message. Discord has no "list replies" endpoint, so this scans the messages
     * posted after the target message (oldest first, 100 per request) and keeps those that reply to it.
     *
     * @param channelId   The ID of the channel or thread containing the message.
     * @param messageId   The ID of the message to find replies for.
     * @param maxMessages Optional maximum number of messages after the target to scan (1-1000, default 500).
     * @return A formatted string with the replies in chronological order and how far the scan went.
     */
    @Tool(name = "get_message_replies", description = "Find replies to a message by scanning the messages posted after it (up to maxMessages, default 500, max 1000). Discord has no replies lookup, so replies outside the scanned window are not found. Costs up to 11 history requests plus a target lookup; prefer a smaller maxMessages when possible")
    public String getMessageReplies(@ToolParam(description = "Discord channel or thread ID") String channelId,
                                    @ToolParam(description = "ID of the message to find replies for") String messageId,
                                    @ToolParam(description = "Maximum number of messages after the target to scan (1-1000, default 500)", required = false) String maxMessages) {
        if (channelId == null || channelId.isEmpty()) {
            throw new IllegalArgumentException("channelId cannot be null");
        }
        if (messageId == null || messageId.isEmpty()) {
            throw new IllegalArgumentException("messageId cannot be null");
        }
        int maxToScan = parseScanLimit(maxMessages);

        MessageChannel channel = getMessageChannelById(channelId);
        if (channel == null) {
            throw new IllegalArgumentException("Channel not found by channelId");
        }
        // Fails with a clear error if the message does not exist in this channel.
        channel.retrieveMessageById(messageId).complete();

        // A reply is always posted after the message it replies to, so walk forward from the target.
        MessageHistory history = channel.getHistoryAfter(messageId, Math.min(100, maxToScan)).complete();
        List<Message> batch = history.getRetrievedHistory();
        List<Message> replies = new ArrayList<>();
        int scanned = 0;
        boolean reachedLatest = false;
        while (true) {
            if (batch.isEmpty()) {
                reachedLatest = true;
                break;
            }
            for (Message m : batch) {
                if (messageId.equals(getRepliedToMessageId(m))) {
                    replies.add(m);
                }
            }
            scanned += batch.size();
            if (scanned >= maxToScan) {
                break;
            }
            batch = history.retrieveFuture(Math.min(100, maxToScan - scanned)).complete();
        }
        // The limit was hit exactly: probe one more message to tell whether anything newer exists.
        if (!reachedLatest) {
            reachedLatest = history.retrieveFuture(1).complete().isEmpty();
        }
        replies.sort(Comparator.comparingLong(Message::getIdLong));

        String coverage = reachedLatest
                ? "up to the latest message"
                : "newer messages were not scanned";
        if (replies.isEmpty()) {
            return String.format("No replies to message %s found (scanned %d messages after it, %s).",
                    messageId, scanned, coverage);
        }
        return String.format("**Found %d replies to message %s (scanned %d messages after it, %s):**\n%s",
                replies.size(), messageId, scanned, coverage, formatScanResults(replies));
    }

    /**
     * Returns the ID of the message that {@code message} replies to, or null if it is not a reply.
     * Only real replies count: forwards, thread starter messages and crossposts also carry a message
     * reference but are different message types.
     */
    private String getRepliedToMessageId(Message message) {
        MessageReference reference = message.getMessageReference();
        if (message.getType() != MessageType.INLINE_REPLY || reference == null) {
            return null;
        }
        return reference.getMessageId();
    }

    private static String formattedContent(String content) {
        if (!content.contains("`") && !content.contains("\n") && !content.contains("\r")) {
            return "```" + content + "```";
        }
        int longestRun = Pattern.compile("`+").matcher(content).results()
                .mapToInt(match -> match.end() - match.start()).max().orElse(0);
        String fence = "`".repeat(Math.max(3, longestRun + 1));
        return "\n" + fence + "\n" + content + "\n" + fence;
    }

    private List<String> formatMessages(List<Message> messages) {
        return messages.stream()
                .map(m -> {
                    String authorName = m.getAuthor().getName();
                    String authorId = m.getAuthor().getId();
                    String timestamp = m.getTimeCreated().toString();
                    String rawContent = m.getContentRaw();
                    String displayContent = m.getContentDisplay();
                    // Use raw content for the availability decision so list and single-message
                    // reads report the same contract. Prefer display content, but fall back to raw
                    // rather than falsely labelling a raw-text message as empty.
                    boolean contentAvailable = isMessageContentAvailable(m, rawContent);
                    String content = contentAvailable
                            ? (!displayContent.isEmpty() || rawContent.isEmpty()
                                    ? displayContent : rawContent)
                            : null;
                    String msgId = m.getId();
                    String repliedToId = getRepliedToMessageId(m);
                    String replyInfo = repliedToId != null ? " [Reply to: " + repliedToId + "]" : "";

                    StringBuilder sb = new StringBuilder();
                    sb.append(String.format("- (ID: %s) **[%s]** (Author ID: %s) `%s`%s: ",
                            msgId,
                            authorName,
                            authorId,
                            timestamp, replyInfo));
                    if (contentAvailable && !content.isEmpty()) {
                        sb.append(formattedContent(content));
                    } else if (contentAvailable) {
                        sb.append("[no text content]");
                    } else {
                        sb.append("[no text content, or content not available to this bot]");
                    }

                    List<Message.Attachment> attachments = m.getAttachments();
                    if (!attachments.isEmpty()) {
                        sb.append("\n  Attachments:");
                        for (Message.Attachment attachment : attachments) {
                            sb.append("\n    - ").append(formatAttachmentSummary(attachment));
                        }
                    }

                    return sb.toString();
                }).toList();
    }


    @Tool(name = "list_pinned_messages", description = "List pinned message IDs and pin timestamps, with a before cursor for pagination")
    public String listPinnedMessages(
            @ToolParam(description = "Text, announcement, or thread channel ID") String channelId,
            @ToolParam(description = "Maximum results, 1 to 50 (default 25)", required = false) Integer limit,
            @ToolParam(description = "Return pins older than this ISO 8601 pin time", required = false) String before) {
        int size = DiscordRest.pageSize(limit);
        if (size > 50) throw new IllegalArgumentException("Discord returns at most 50 pins per page");
        Route.CompiledRoute route = DiscordRest.route(Method.GET, "channels/{channel_id}/messages/pins", channelId);
        route = route.withQueryParams("limit", Integer.toString(size));
        if (before != null && !before.isBlank()) {
            try {
                route = route.withQueryParams("before", OffsetDateTime.parse(before).toInstant().toString());
            } catch (DateTimeParseException error) {
                throw new IllegalArgumentException("before must be an ISO 8601 pin timestamp with a time zone", error);
            }
        }
        String json = DiscordRest.request(jda, route, null);
        try {
            DataObject response = DataObject.fromJson(json);
            DataArray pins = DataArray.empty();
            DataArray items = response.getArray("items");
            for (int i = 0; i < items.length(); i++) {
                DataObject item = items.getObject(i);
                pins.add(DataObject.empty().put("messageId", item.getObject("message").getString("id"))
                        .put("pinnedAt", item.getString("pinned_at")));
            }
            return DataObject.empty().put("channelId", channelId).put("pins", pins)
                    .put("hasMore", response.getBoolean("has_more")).toString();
        } catch (ParsingException error) {
            throw new IllegalStateException("Discord returned an unreadable pin listing for the channel", error);
        }
    }

    @Tool(name = "set_message_pin", description = "Set whether a message is pinned in its channel")
    public String setMessagePin(
            @ToolParam(description = "Text, announcement, or thread channel ID") String channelId,
            @ToolParam(description = "Message ID") String messageId,
            @ToolParam(description = "True to pin, false to unpin") Boolean pinned) {
        if (pinned == null) {
            throw new IllegalArgumentException("pinned must be true or false");
        }
        return pinned ? pinMessage(channelId, messageId) : unpinMessage(channelId, messageId);
    }

    @Tool(name = "pin_message", description = "Pin a message in a channel")
    public String pinMessage(
            @ToolParam(description = "Text, announcement, or thread channel ID") String channelId,
            @ToolParam(description = "Message ID") String messageId) {
        requireMessageChannel(channelId).pinMessageById(messageId).complete();
        return "Pinned message " + messageId;
    }

    @Tool(name = "unpin_message", description = "Remove a message from channel pins")
    public String unpinMessage(
            @ToolParam(description = "Text, announcement, or thread channel ID") String channelId,
            @ToolParam(description = "Message ID") String messageId) {
        requireMessageChannel(channelId).unpinMessageById(messageId).complete();
        return "Unpinned message " + messageId;
    }

    @Tool(name = "list_message_reaction_users", description = "List users who reacted with a specified emoji")
    public String listMessageReactionUsers(
            @ToolParam(description = "Text, announcement, or thread channel ID") String channelId,
            @ToolParam(description = "Message ID") String messageId,
            @ToolParam(description = "Unicode emoji or formatted custom emoji such as <:name:id>") String emoji,
            @ToolParam(description = "Maximum results, 1–100 (default 25)", required = false) Integer limit) {
        return DataArray.fromCollection(requireMessageChannel(channelId)
                .retrieveReactionUsersById(messageId, Emoji.fromFormatted(emoji))
                .limit(DiscordRest.pageSize(limit)).complete().stream().map(User::getId).toList()).toString();
    }

    @Tool(name = "get_message_poll", description = "Read a poll's answer IDs, vote totals, and finalization state")
    public String getMessagePoll(
            @ToolParam(description = "Text, announcement, or thread channel ID") String channelId,
            @ToolParam(description = "Message ID") String messageId) {
        Message message = requireMessageChannel(channelId).retrieveMessageById(messageId).complete();
        var poll = message.getPoll();
        if (poll == null) {
            if (!isMessageContentAvailable(message, message.getContentRaw())) {
                throw new IllegalStateException("Poll content is unavailable. Enable the Discord Message Content Intent"
                        + " and set DISCORD_MCP_ENABLE_MESSAGE_CONTENT=true to read member-authored polls.");
            }
            throw new IllegalArgumentException("Message does not contain a poll");
        }
        DataArray answers = DataArray.empty();
        for (var answer : poll.getAnswers()) {
            answers.add(DataObject.empty().put("id", answer.getId()).put("text", answer.getText())
                    .put("votes", answer.getVotes()));
        }
        return DataObject.empty()
                .put("question", poll.getQuestion().getText())
                .put("finalized", poll.isFinalizedVotes())
                .put("answers", answers)
                .toString();
    }

    @Tool(name = "list_poll_voters", description = "List user IDs for a poll answer")
    public String listPollVoters(
            @ToolParam(description = "Text, announcement, or thread channel ID") String channelId,
            @ToolParam(description = "Message ID") String messageId,
            @ToolParam(description = "Poll answer ID from get_message_poll") long answerId,
            @ToolParam(description = "Maximum results, 1–100 (default 25)", required = false) Integer limit) {
        return DataArray.fromCollection(requireMessageChannel(channelId)
                .retrievePollVotersById(messageId, answerId)
                .limit(DiscordRest.pageSize(limit)).complete().stream().map(User::getId).toList()).toString();
    }

    @Tool(name = "close_message_poll", description = "End voting on a poll posted by the bot")
    public String closeMessagePoll(
            @ToolParam(description = "Text, announcement, or thread channel ID") String channelId,
            @ToolParam(description = "Message ID") String messageId) {
        return "Closed poll " + requireMessageChannel(channelId).endPollById(messageId).complete().getId();
    }

    private MessageChannel requireMessageChannel(String channelId) {
        MessageChannel channel = getMessageChannelById(channelId);
        if (channel == null) {
            throw new IllegalArgumentException("Message channel not found");
        }
        return channel;
    }

    @Tool(name = "clear_message_reactions", description = "Remove all reactions on a message, or all reactions for the specified emoji")
    public String clearMessageReactions(
            @ToolParam(description = "Discord channel ID") String channelId,
            @ToolParam(description = "Discord message ID") String messageId,
            @ToolParam(description = "Omit to clear all emoji reactions", required = false) String emoji) {
        var channel = requireGuildMessageChannel(channelId);
        if (emoji == null) {
            channel.clearReactionsById(messageId).complete();
        } else {
            if (emoji.isBlank()) {
                throw new IllegalArgumentException("emoji must identify a reaction. Omit it to clear all reactions.");
            }
            channel.clearReactionsById(messageId, Emoji.fromFormatted(emoji)).complete();
        }
        return "Cleared reactions on message " + messageId;
    }

    @Tool(name = "bulk_delete_messages", description = "Delete 2 to 100 specified messages from one guild channel. Discord rejects messages older than two weeks.")
    public String bulkDeleteMessages(
            @ToolParam(description = "Discord channel ID") String channelId,
            @ToolParam(description = "Comma-separated message IDs") String messageIds) {
        if (messageIds == null || messageIds.length() > 2_400) {
            throw new IllegalArgumentException("Supply 2 to 100 comma-separated message IDs");
        }
        String[] requestedIds = messageIds.split(",", -1);
        List<String> ids = java.util.Arrays.stream(requestedIds)
                .map(String::trim).map(DiscordSnowflake::canonicalize).distinct().toList();
        if (ids.size() < 2 || ids.size() > 100 || ids.size() != requestedIds.length) {
            throw new IllegalArgumentException("Supply 2 to 100 distinct message IDs");
        }
        requireGuildMessageChannel(channelId).deleteMessagesByIds(ids).complete();
        return "Discord accepted the bulk deletion request for " + ids.size() + " IDs";
    }

    private GuildMessageChannel requireGuildMessageChannel(String channelId) {
        if (!(requireMessageChannel(channelId) instanceof GuildMessageChannel channel)) {
            throw new IllegalArgumentException("This operation requires a guild message channel");
        }
        return channel;
    }
}
