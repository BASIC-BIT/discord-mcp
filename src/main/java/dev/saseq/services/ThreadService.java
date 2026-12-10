package dev.saseq.services;

import dev.saseq.DiscordSnowflake;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.attribute.IThreadContainer;
import net.dv8tion.jda.api.entities.channel.concrete.NewsChannel;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.exceptions.InsufficientPermissionException;
import net.dv8tion.jda.api.utils.data.DataArray;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

@Service
public class ThreadService {

    private final JDA jda;

    @Value("${DISCORD_GUILD_ID:}")
    private String defaultGuildId;

    public ThreadService(JDA jda) {
        this.jda = jda;
    }

    private String resolveGuildId(String guildId) {
        if ((guildId == null || guildId.isEmpty()) && defaultGuildId != null && !defaultGuildId.isEmpty()) {
            return defaultGuildId;
        }
        return guildId;
    }

    /**
     * Lists the threads of a single channel: its active threads plus its most recent archived public threads.
     * Works for every channel type that can contain threads (text, news, forum and media channels).
     *
     * @param channelId The ID of the parent channel.
     * @return A formatted string listing each thread with its ID, status, creation time and jump URL.
     */
    @Tool(name = "list_threads", description = "List the threads of one channel (text, news, forum or media): active threads plus up to 100 recent archived public threads. A returned thread ID can be used as channelId in read_messages and send_message. Calling this also makes archived threads of the channel usable in get_thread_info and the message tools")
    public String listThreads(@ToolParam(description = "ID of the parent channel that contains the threads") String channelId) {
        if (channelId == null || channelId.isEmpty()) {
            throw new IllegalArgumentException("channelId cannot be null");
        }

        GuildChannel guildChannel = jda.getGuildChannelById(channelId);
        if (!(guildChannel instanceof IThreadContainer container)) {
            throw new IllegalArgumentException("Channel not found by channelId or it cannot contain threads");
        }

        List<ThreadChannel> threads = new ArrayList<>(container.getThreadChannels());
        String archivedNote = "";
        try {
            for (ThreadChannel archived : container.retrieveArchivedPublicThreadChannels().limit(100).complete()) {
                if (threads.stream().noneMatch(t -> t.getId().equals(archived.getId()))) {
                    threads.add(archived);
                }
            }
        } catch (InsufficientPermissionException e) {
            archivedNote = "\n(Archived threads were not listed: the bot lacks the " + e.getPermission().getName() + " permission)";
        }

        if (threads.isEmpty()) {
            return "No threads found in channel " + guildChannel.getName() + " (ID: " + channelId + ")." + archivedNote;
        }

        String omitted = threads.size() > 100
                ? "\nShowing first 100 of " + threads.size() + " threads." : "";
        return "Retrieved " + threads.size() + " threads in #" + guildChannel.getName() + ":\n" +
                threads.stream()
                        .limit(100)
                        .map(t -> String.format(
                                "- **%s** (ID: %s)\n" +
                                        "  • Archived: %s\n" +
                                        "  • Locked: %s\n" +
                                        "  • Created: %s\n" +
                                        "  • Messages: %d\n" +
                                        "  • Jump URL: %s",
                                t.getName(),
                                t.getId(),
                                t.isArchived(),
                                t.isLocked(),
                                t.getTimeCreated(),
                                t.getMessageCount(),
                                t.getJumpUrl()))
                        .collect(Collectors.joining("\n")) + archivedNote + omitted;
    }

    /**
     * Retrieves detailed information about a specific thread.
     *
     * @param threadId The ID of the thread.
     * @return A formatted string with the thread's name, parent channel, owner, state and counters.
     */
    @Tool(name = "get_thread_info", description = "Get detailed information about a thread: parent channel, owner, archived/locked state, creation time, message and member counts. Archived threads are found only after list_threads has been called on their parent channel")
    public String getThreadInfo(@ToolParam(description = "Thread ID") String threadId) {
        if (threadId == null || threadId.isEmpty()) {
            throw new IllegalArgumentException("threadId cannot be null");
        }

        ThreadChannel thread = jda.getThreadChannelById(threadId);
        if (thread == null) {
            throw new IllegalArgumentException("Thread not found by threadId. If it is archived, call list_threads on its parent channel first");
        }

        String owner = thread.getOwner() != null
                ? thread.getOwner().getUser().getName() + " (ID: " + thread.getOwnerId() + ")"
                : "unknown (ID: " + thread.getOwnerId() + ")";

        return String.format(
                "Thread: **%s** (ID: %s)\n" +
                        "• Type: %s\n" +
                        "• Parent channel: #%s (ID: %s)\n" +
                        "• Owner: %s\n" +
                        "• Created: %s\n" +
                        "• Archived: %s\n" +
                        "• Locked: %s\n" +
                        "• Messages: %d\n" +
                        "• Members: %d\n" +
                        "• Jump URL: %s",
                thread.getName(),
                thread.getId(),
                thread.getType().name(),
                thread.getParentChannel().getName(),
                thread.getParentChannel().getId(),
                owner,
                thread.getTimeCreated(),
                thread.isArchived(),
                thread.isLocked(),
                thread.getMessageCount(),
                thread.getMemberCount(),
                thread.getJumpUrl());
    }

    /**
     * Lists all active threads in a specified Discord server.
     *
     * @param guildId Optional ID of the Discord server (guild). If not provided, the default server will be used.
     * @return A formatted string listing all active threads in the server, including their name, ID, and parent channel.
     */
    @Tool(name = "list_active_threads", description = "List all active threads in the server")
    public String listActiveThreads(@ToolParam(description = "Discord server ID", required = false) String guildId) {
        guildId = resolveGuildId(guildId);
        if (guildId == null || guildId.isEmpty()) {
            throw new IllegalArgumentException("guildId cannot be null");
        }

        Guild guild = jda.getGuildById(guildId);
        if (guild == null) {
            throw new IllegalArgumentException("Discord server not found by guildId");
        }

        // Retrieve active threads from Discord API
        List<ThreadChannel> threads = guild.retrieveActiveThreads().complete();

        if (threads.isEmpty()) {
            return "No active threads found in the server.";
        }

        return "Retrieved " + threads.size() + " active threads:\n" +
                threads.stream()
                        .map(t -> {
                            String parentName = t.getParentChannel() != null ? t.getParentChannel().getName() : "unknown";
                            String archived = t.isArchived() ? " (archived)" : "";
                            return "- " + t.getName() + " (ID: " + t.getId() + ") in #" + parentName + archived;
                        })
                        .collect(Collectors.joining("\n"));
    }

    @Tool(name = "create_thread", description = "Create an ordinary public or private thread")
    public String createThread(
            @ToolParam(description = "Parent text channel ID") String channelId,
            @ToolParam(description = "Thread name (1–100 characters)") String name,
            @ToolParam(description = "Create a private thread (default false)", required = false) Boolean privateThread) {
        return "Created thread " + requireThreadParent(channelId)
                .createThreadChannel(name, Boolean.TRUE.equals(privateThread)).complete().getId();
    }

    @Tool(name = "create_thread_from_message", description = "Start a public thread from an existing message")
    public String createThreadFromMessage(
            @ToolParam(description = "Parent text or announcement channel ID") String channelId,
            @ToolParam(description = "Message ID") String messageId,
            @ToolParam(description = "Thread name (1–100 characters)") String name) {
        return "Created thread " + requireThreadParent(channelId)
                .createThreadChannel(name, messageId).complete().getId();
    }

    @Tool(name = "join_thread", description = "Join a thread as the bot")
    public String joinThread(
            @ToolParam(description = "Thread channel ID") String threadId) {
        requireThread(threadId).join().complete();
        return "Joined thread " + threadId;
    }

    @Tool(name = "leave_thread", description = "Leave a thread as the bot")
    public String leaveThread(
            @ToolParam(description = "Thread channel ID") String threadId) {
        requireThread(threadId).leave().complete();
        return "Left thread " + threadId;
    }

    @Tool(name = "list_thread_members", description = "List member user IDs in a thread")
    public String listThreadMembers(
            @ToolParam(description = "Thread channel ID") String threadId,
            @ToolParam(description = "Maximum results, 1–100 (default 25)", required = false) Integer limit) {
        return DataArray.fromCollection(requireThread(threadId).retrieveThreadMembers()
                .limit(DiscordRest.pageSize(limit)).complete().stream()
                .map(member -> member.getUser().getId()).toList()).toString();
    }

    @Tool(name = "add_thread_member", description = "Add a member to a thread")
    public String addThreadMember(
            @ToolParam(description = "Thread channel ID") String threadId,
            @ToolParam(description = "Discord user ID") String userId) {
        requireThread(threadId).addThreadMemberById(userId).complete();
        return "Added member " + userId + " to thread " + threadId;
    }

    @Tool(name = "remove_thread_member", description = "Remove a member from a thread")
    public String removeThreadMember(
            @ToolParam(description = "Thread channel ID") String threadId,
            @ToolParam(description = "Discord user ID") String userId) {
        requireThread(threadId).removeThreadMemberById(userId).complete();
        return "Removed member " + userId + " from thread " + threadId;
    }

    private ThreadChannel requireThread(String threadId) {
        if (!DiscordSnowflake.isValid(threadId)) {
            throw new IllegalArgumentException("threadId must be a Discord snowflake");
        }
        ThreadChannel thread = jda.getThreadChannelById(DiscordSnowflake.canonicalize(threadId));
        if (thread == null) {
            throw new IllegalArgumentException("Thread not found. For an archived public thread, call list_threads on its parent first.");
        }
        return thread;
    }

    private IThreadContainer requireThreadParent(String channelId) {
        if (!DiscordSnowflake.isValid(channelId)) {
            throw new IllegalArgumentException("channelId must be a Discord snowflake");
        }
        GuildChannel channel = jda.getGuildChannelById(DiscordSnowflake.canonicalize(channelId));
        if (channel instanceof TextChannel text) {
            return text;
        }
        if (channel instanceof NewsChannel news) {
            return news;
        }
        if (channel == null) {
            throw new IllegalArgumentException("Thread parent channel not found");
        }
        throw new IllegalArgumentException("Ordinary threads require a text or announcement channel."
                + " Use create_forum_post for a forum or media channel.");
    }
}
