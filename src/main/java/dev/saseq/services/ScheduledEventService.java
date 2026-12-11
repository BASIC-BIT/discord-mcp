package dev.saseq.services;

import dev.saseq.DiscordSnowflake;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Icon;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.ScheduledEvent;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.exceptions.ParsingException;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.requests.Method;
import net.dv8tion.jda.api.requests.Route;
import net.dv8tion.jda.api.utils.TimeUtil;
import net.dv8tion.jda.api.utils.data.DataArray;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.api.utils.data.DataType;
import net.dv8tion.jda.internal.requests.RestActionImpl;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.stream.Collectors;

@Service
public class ScheduledEventService {

    private final JDA jda;

    static final String RECURRENCE_PARAM =
            "Recurrence rule as JSON. {\"frequency\": 2} is usually all you need: it recurs weekly "
                    + "on whatever the start time falls on. frequency: 0=yearly, 1=monthly, 2=weekly, 3=daily. "
                    + "by_weekday: 0=Monday..6=Sunday, and a weekly rule accepts exactly one day. "
                    + "IMPORTANT: Discord evaluates recurrence against the UTC date of the start time, "
                    + "not its local date, so a 22:00 US-Eastern event recurs on the FOLLOWING weekday. "
                    + "Prefer to omit the selector: for weekly, monthly and yearly it is derived from the "
                    + "start time correctly, and a supplied one must match the UTC date or it is rejected. "
                    + "interval may exceed 1 only for weekly (every-other-week). "
                    + "by_n_weekday is monthly only; by_month with by_month_day is yearly only. "
                    + "count, end and by_year_day are set by Discord and must be omitted. "
                    + "Defaults its start to the event's start time. "
                    + "On edit, pass \"null\" to remove recurrence and make the event a one-off; "
                    + "omitting this parameter leaves any existing recurrence untouched.";

    @Value("${DISCORD_GUILD_ID:}")
    private String defaultGuildId;

    /**
     * The only directory {@code set_guild_scheduled_event_image} may read a cover from.
     *
     * <p>The same variable {@code send_file} uses, and a separate field rather than a shared bean
     * because Spring injects per-bean. Unset disables only the {@code filePath} half of that
     * tool; {@code imageUrl} needs no filesystem access and keeps working. Package-private so
     * tests can set it without Spring.
     */
    @Value("${DISCORD_MCP_FILE_ROOT:}")
    String coverFileRoot;

    /**
     * Where {@code download_attachment} writes, read here only to refuse reading covers out of it.
     * See {@link #coverRoot()}. Package-private for the same reason as {@link #coverFileRoot}.
     */
    @Value("${DISCORD_MCP_DOWNLOAD_ROOT:}")
    String downloadRoot;

    /**
     * Opts a deployment out of the overlap refusal in {@link #coverRoot()}.
     *
     * <p>Exactly {@code "true"} enables it, case-insensitively, and anything else — including
     * {@code "1"} and {@code "yes"} — leaves the refusal in place. A variable whose whole purpose
     * is to drop a check should not be satisfiable by accident.
     *
     * <p>The refusal it removes was never a boundary. {@link #coverRoot()} says so at length: with
     * the roots chained, {@code download_attachment} then {@code send_file} then {@code imageUrl}
     * reaches the same end state in three calls and no local path at all. So a deployment that
     * grants those tools has already accepted the exposure, and the refusal is only costing it
     * the {@code filePath} branch. This is for the deployment that keeps one media directory on
     * purpose: what the agent downloads, what it is sent, and what it generates all land in one
     * place, and covers are set from there.
     *
     * <p>Package-private for the same reason as {@link #coverFileRoot}.
     */
    @Value("${DISCORD_MCP_ALLOW_SHARED_ROOT:}")
    String allowSharedRoot;

    /**
     * A local pre-check on cover size, set deliberately low.
     *
     * <p>What is known: Discord does not document a ceiling for this endpoint; {@link Icon}
     * base64-encodes the body into a JSON PATCH, so the request is about a third larger than the
     * file; and oversized JSON bodies are refused with error 40005 at a threshold that is also
     * undocumented. What that adds up to is a band of files that pass a generous local check and
     * are then rejected remotely, after the upload has been spent.
     *
     * <p>So this is not an attempt to mirror Discord's limit. It is sized against what a cover
     * actually is: an image displayed at 800x320, which is around a megabyte as a 2048-wide PNG.
     * Several times that is already far past anything that has been cropped and scaled for the
     * slot, so rejecting it locally — with advice, before spending the upload — is more useful
     * than forwarding it. Raise it if a real ceiling is ever established; the failure it trades
     * away is the expensive one.
     *
     * <p>Tripping it is an ordinary outcome rather than an unusual one: a source poster is
     * commonly a full-resolution square or portrait master that has to be cropped to the display
     * shape anyway, and those routinely exceed it.
     *
     * <p>The {@code @Tool} description states it too, where it reads as a fact about Discord
     * rather than about this server. It is concatenated from {@link #MAX_COVER_MB} rather than
     * written out, so the two cannot disagree: an annotation value takes a constant expression,
     * and the alternative was a note asking whoever raises this to remember a string.
     */
    private static final int MAX_COVER_MB = 5;

    private static final int MAX_COVER_BYTES = MAX_COVER_MB * 1024 * 1024;

    public ScheduledEventService(JDA jda) {
        this.jda = jda;
    }

    private String resolveGuildId(String guildId) {
        if ((guildId == null || guildId.isEmpty()) && defaultGuildId != null && !defaultGuildId.isEmpty()) {
            return defaultGuildId;
        }
        return guildId;
    }

    private Guild getGuild(String guildId) {
        guildId = resolveGuildId(guildId);
        if (guildId == null || guildId.isEmpty()) {
            throw new IllegalArgumentException("guildId cannot be null");
        }
        Guild guild = jda.getGuildById(guildId);
        if (guild == null) {
            throw new IllegalArgumentException("Discord server not found by guildId");
        }
        return guild;
    }

    private ScheduledEvent getEvent(Guild guild, String eventId) {
        if (eventId == null || eventId.isEmpty()) {
            throw new IllegalArgumentException("eventId cannot be null");
        }
        ScheduledEvent event = guild.getScheduledEventById(eventId);
        if (event == null) {
            throw new IllegalArgumentException("Scheduled event not found by eventId");
        }
        return event;
    }

    private OffsetDateTime parseTime(String time) {
        try {
            return OffsetDateTime.parse(time);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Invalid ISO8601 timestamp: " + time);
        }
    }

    /**
     * Read a scheduled event as raw JSON.
     *
     * <p>JDA has no representation for {@code recurrence_rule}, so a recurring event is
     * indistinguishable from a one-off through the normal entity. Routed through JDA's own request
     * stack rather than a separate HTTP client, so it shares the bot token, the rate limiter, and
     * the retry behaviour instead of quietly becoming an unmetered second path to Discord.
     */
    private DataObject fetchRaw(String guildId, String eventId) {
        Route.CompiledRoute route = Route.custom(Method.GET, "guilds/{guild_id}/scheduled-events/{event_id}")
                .compile(requireSnowflake(guildId, "guildId"), requireSnowflake(eventId, "eventId"));
        var parseFailure = new AtomicReference<RuntimeException>();
        DataObject event = new RestActionImpl<DataObject>(jda, route, (response, request) -> {
            // JDA can throw while decoding an HTTP response. Throwing out of its callback
            // leaves the waiting action unfinished, so report the parse failure after completion.
            try {
                return response.getObject();
            } catch (RuntimeException e) {
                parseFailure.set(e);
                return null;
            }
        }).complete();
        if (event == null) {
            RuntimeException cause = parseFailure.get();
            throw new ParsingException("Discord scheduled event response is unreadable"
                    + (cause == null ? "" : reason(cause)), cause);
        }
        return event;
    }

    /** The guild's scheduled events as raw JSON, for the fields JDA's entities do not carry. */
    private DataArray fetchRawList(String guildId) {
        Route.CompiledRoute route = Route.custom(Method.GET, "guilds/{guild_id}/scheduled-events")
                .compile(requireSnowflake(guildId, "guildId"));
        return new RestActionImpl<DataArray>(jda, route,
                (response, request) -> response.getArray()).complete();
    }

    private DataObject patchRaw(String guildId, String eventId, DataObject body) {
        Route.CompiledRoute route = Route.custom(Method.PATCH, "guilds/{guild_id}/scheduled-events/{event_id}")
                .compile(requireSnowflake(guildId, "guildId"), requireSnowflake(eventId, "eventId"));
        return new RestActionImpl<DataObject>(jda, route, body,
                (response, request) -> response.getObject()).complete();
    }

    /**
     * Refuse anything that is not a snowflake before it becomes part of a route.
     *
     * <p>{@code Route#compile} substitutes placeholders textually, with no percent-encoding, and
     * the result is concatenated onto the API prefix and handed to OkHttp, which canonicalises dot
     * segments. A value containing {@code /}, {@code ..}, {@code ?} or {@code #} therefore chooses
     * which endpoint the bot token is spent on rather than which event is addressed.
     *
     * <p>Every tool that goes through the cache gets this for free from
     * {@code MiscUtil.parseSnowflake} inside {@code getScheduledEventById}. These routes bypass the
     * cache deliberately — an event created seconds ago is not in it — so the check has to be here
     * rather than inherited. Applied at the route rather than at each tool so a future caller
     * cannot reintroduce the gap by forgetting it.
     */
    private static String requireSnowflake(String id, String paramName) {
        if (!isSnowflake(id)) {
            // Both halves named: "digits only" alone tells the caller of a 20-digit id that its
            // digits are the problem, and the obvious next move is to send it again.
            throw new IllegalArgumentException(paramName
                    + " must be a Discord snowflake: ASCII digits, within 64-bit range");
        }
        return id;
    }

    /**
     * Whether a string is a Discord id: ASCII digits, and a value a snowflake can hold.
     *
     * <p>{@code Character.isDigit} is not this check — it is true for every Unicode decimal digit,
     * so Arabic-Indic numerals would pass a test whose message says digits. Neither is
     * {@code MiscUtil.parseSnowflake} on its own, which accepts a leading sign. Nothing here is a
     * traversal defence, {@code /} and {@code .} are excluded either way; it is about the promise
     * the name makes being the promise the code keeps.
     *
     * <p>The range matters for the same reason: 20 digits is a legal length and still overflows,
     * and JDA's own parse of such a value throws rather than addressing the event the caller meant.
     *
     * <p>Package-private because {@link LiveEventDetails} needs the predicate rather than the
     * refusal — an id that is not a snowflake cannot match a listed event, whose ids come from JDA
     * entities, so recording one would manufacture a "Discord has an event this list does not"
     * claim out of a malformed field.
     */
    static boolean isSnowflake(String id) {
        return DiscordSnowflake.isUnsignedValue(id);
    }

    /**
     * Apply a recurrence change, reporting precisely what already landed if it fails.
     *
     * <p>The ordinary fields are written by JDA's manager before this runs, so a failure here
     * leaves a half-applied edit. Saying which half is the difference between a caller who can fix
     * it and one who has to go and look. Creation can compensate by deleting the event it just
     * made; an edit has nothing equivalent to undo, and an honest report beats a rollback that
     * would itself be a second fallible write.
     */
    private void patchRecurrence(Guild guild, ScheduledEvent event, DataObject body, String applied) {
        try {
            patchRaw(guild.getId(), event.getId(), body);
        } catch (RuntimeException e) {
            // A thrown request does not prove the change did not happen — a lost response after
            // Discord processed the PATCH looks identical from here. Rather than assert an outcome
            // we cannot know, read the event back and report what is actually true.
            String outcome;
            try {
                DataObject after = fetchRaw(guild.getId(), event.getId());
                DataObject rule = RecurrenceRule.of(after);
                outcome = rule == null
                        ? " The event is currently not recurring."
                        : " The event currently recurs: " + RecurrenceRule.describe(rule) + ".";
            } catch (RuntimeException unverifiable) {
                outcome = " Could not read the event back, so whether the recurrence change applied is"
                        + " unknown — check the event before retrying.";
            }
            throw new IllegalArgumentException(
                    "The recurrence change failed: " + e.getMessage() + ". "
                            + (applied.isEmpty()
                            ? "Nothing else was changed."
                            : "These changes were already applied and remain in effect: " + applied + ".")
                            + outcome);
        }
    }

    /** Human list of the fields JDA's manager has already written. */
    private String describeApplied(String name, String description, String scheduledStartTime,
                                   OffsetDateTime endTime, String location, Integer statusCode) {
        List<String> parts = new ArrayList<>();
        if (name != null && !name.isEmpty()) parts.add("name");
        if (description != null && !description.isEmpty()) parts.add("description");
        if (scheduledStartTime != null && !scheduledStartTime.isEmpty()) parts.add("start time");
        if (endTime != null) parts.add("end time");
        if (location != null && !location.isEmpty()) parts.add("location");
        if (statusCode != null) parts.add("status");
        return String.join(", ", parts);
    }

    /**
     * Works out the end time an edit should apply, which is usually one the caller did not supply.
     *
     * <p>Discord stores start and end independently and validates that end is after start, so
     * moving a dated event's start without its end is rejected outright — the failure the staff
     * agent hit trying to shift three weekly classes four weeks out. Nothing in the rejection says
     * the end time is the problem, and the obvious workaround is to delete and recreate the
     * series, which loses its ID, its subscribers, and its history.
     *
     * <p>So an omitted {@code scheduledEndTime} means "keep the duration", not "leave the end
     * alone": the end moves by the same amount as the start. That is what shifting an event
     * already means to whoever asked for it. Preserving the elapsed duration rather than the
     * wall-clock end is deliberate — an event moved across a DST boundary should still run for an
     * hour, not for fifty-nine minutes or sixty-one.
     *
     * @param raw the live event as returned by {@link #fetchRaw}, which is the authority for
     *            the current times — JDA's cached entity can lag an out-of-band edit
     * @return the end time to set, or {@code null} to leave it untouched
     */
    // Package-private so the duration-preserving cases can be tested without a live event.
    OffsetDateTime resolveEndTime(DataObject raw, String scheduledStartTime, String scheduledEndTime) {
        boolean movingStart = scheduledStartTime != null && !scheduledStartTime.isEmpty();
        // Read from the live GET rather than JDA's cache. The cached entity can be behind an
        // out-of-band edit, or behind an earlier edit whose gateway update has not arrived yet,
        // and a stale duration would then be applied silently — or a stale null end would skip
        // the shift entirely and let the move fail exactly as it did before this existed. The
        // caller has already fetched this, and whenever the start is moving that fetch is
        // guaranteed to have succeeded, because a failed read throws before reaching here.
        String currentStart = raw.getString("scheduled_start_time", null);
        String currentEnd = raw.getString("scheduled_end_time", null);

        OffsetDateTime effectiveStart = movingStart
                ? parseTime(scheduledStartTime)
                : (currentStart == null ? null : parseTime(currentStart));

        if (scheduledEndTime != null && !scheduledEndTime.isEmpty()) {
            OffsetDateTime end = parseTime(scheduledEndTime);
            // Discord rejects the whole manager update for an end at or before the start, with
            // the same opaque server-side error this parameter exists to stop people hitting.
            if (effectiveStart != null && !end.isAfter(effectiveStart)) {
                throw new IllegalArgumentException(
                        "scheduledEndTime " + scheduledEndTime + " is not after the start time "
                                + effectiveStart + (movingStart
                                ? ", which this call is moving the event to. Move the end past it, or "
                                + "omit it and it will follow the start automatically."
                                : ". Pass scheduledStartTime too if you meant to move both."));
            }
            return end;
        }

        if (!movingStart) {
            return null;
        }
        // Stage and voice events carry no end time at all, so there is no duration to preserve
        // and setting one would invent a constraint the event did not have.
        if (currentStart == null || currentEnd == null) {
            return null;
        }
        return effectiveStart.plus(Duration.between(parseTime(currentStart), parseTime(currentEnd)));
    }

    /**
     * Whether two ISO8601 strings denote the same moment.
     *
     * <p>String equality is wrong here. Discord normalises the timestamps it returns, so the value
     * from a raw GET routinely differs textually from the one the caller sent for the same instant
     * — {@code 2026-08-06T01:00:00+00:00} against {@code 2026-08-05T20:00:00-05:00}. Comparing text
     * would reject correct input.
     */
    private boolean sameInstant(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        try {
            return OffsetDateTime.parse(a).toInstant().equals(OffsetDateTime.parse(b).toInstant());
        } catch (DateTimeParseException e) {
            return a.equals(b);
        }
    }

    /**
     * Parse the status parameter once, so the terminal-transition guard and the setter can never
     * disagree about what the caller asked for.
     *
     * @return the status code, or null when no status change was requested
     */
    private Integer parseStatus(String status) {
        if (status == null || status.isBlank()) {
            return null;
        }
        int code;
        try {
            code = Integer.parseInt(status.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    "status must be 1 (Scheduled), 2 (Active), 3 (Completed), or 4 (Canceled), got: " + status);
        }
        if (code < 1 || code > 4) {
            throw new IllegalArgumentException(
                    "status must be 1 (Scheduled), 2 (Active), 3 (Completed), or 4 (Canceled), got: " + code);
        }
        return code;
    }

    /** Whether two rules pick the same point in the cycle, ignoring the anchor timestamp. */
    private boolean sameSelectors(DataObject a, DataObject b) {
        for (String selector : List.of("by_weekday", "by_n_weekday", "by_month", "by_month_day")) {
            boolean hasLeft = a.hasKey(selector) && !a.isNull(selector);
            boolean hasRight = b.hasKey(selector) && !b.isNull(selector);
            if (hasLeft != hasRight) {
                return false;
            }
            if (!hasLeft) {
                continue;
            }
            if (selector.equals("by_n_weekday")) {
                // Field by field, not serialised text: Discord may return {"day":2,"n":1} where we
                // build {"n":1,"day":2}, and reporting that as a schedule change would be a false
                // alarm on the loudest message this tool produces.
                DataObject left = a.getArray(selector).getObject(0);
                DataObject right = b.getArray(selector).getObject(0);
                if (left.getInt("n", -1) != right.getInt("n", -1)
                        || left.getInt("day", -1) != right.getInt("day", -1)) {
                    return false;
                }
                continue;
            }
            if (!a.getArray(selector).toString().equals(b.getArray(selector).toString())) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether the caller is asking to turn a recurring event back into a one-off.
     *
     * <p>Needs its own spelling because an absent parameter already means "leave recurrence alone",
     * so there is no way to express {@code recurrence_rule: null} otherwise.
     */
    private boolean isClearRequest(String recurrenceRule) {
        if (recurrenceRule == null) {
            return false;
        }
        String trimmed = recurrenceRule.trim();
        return trimmed.equalsIgnoreCase("null") || trimmed.equalsIgnoreCase("none");
    }

    private String formatEvent(ScheduledEvent event) {
        StringBuilder sb = new StringBuilder();
        sb.append("**").append(event.getName()).append("** (ID: ").append(event.getId()).append(")\n");
        sb.append("  • Type: ").append(event.getType()).append("\n");
        sb.append("  • Status: ").append(event.getStatus()).append("\n");
        sb.append("  • Start: ").append(event.getStartTime());
        if (event.getEndTime() != null) sb.append("\n  • End: ").append(event.getEndTime());
        if (event.getChannel() != null) {
            sb.append("\n  • Channel: ").append(event.getChannel().getName())
                    .append(" (ID: ").append(event.getChannel().getId()).append(")");
        }
        if (event.getLocation() != null && !event.getLocation().isEmpty()) {
            sb.append("\n  • Location: ").append(event.getLocation());
        }
        if (event.getDescription() != null && !event.getDescription().isEmpty()) {
            sb.append("\n  • Description: ").append(event.getDescription());
        }
        // No cover line here on purpose. formatEvent's only caller is createScheduledEvent, on an
        // event made moments earlier by a call that cannot set an image, so it could only ever
        // print "none". listScheduledEvents reports the cover, from a live read.
        sb.append("\n  • Interested: ").append(event.getInterestedUserCount()).append(" users");
        return sb.toString();
    }

    @Tool(name = "create_guild_scheduled_event", description = "Schedule a new event on the server (voice, stage, or external)")
    public String createScheduledEvent(
            @ToolParam(description = "Discord server ID", required = false) String guildId,
            @ToolParam(description = "Name of the event") String name,
            @ToolParam(description = "Description of the event", required = false) String description,
            @ToolParam(description = "ISO8601 timestamp for when the event starts") String scheduledStartTime,
            @ToolParam(description = "ISO8601 timestamp for when the event ends (Required for External events)", required = false) String scheduledEndTime,
            @ToolParam(description = "Type of event: 1=Stage Instance, 2=Voice, 3=External") String entityType,
            @ToolParam(description = "Channel ID (Required for types 1 and 2)", required = false) String channelId,
            @ToolParam(description = "Location or link (Required for type 3 - External)", required = false) String location,
            @ToolParam(description = RECURRENCE_PARAM, required = false) String recurrenceRule) {

        Guild guild = getGuild(guildId);
        if (name == null || name.isEmpty()) throw new IllegalArgumentException("name cannot be null");
        if (entityType == null || entityType.isEmpty()) throw new IllegalArgumentException("entityType cannot be null");

        int type = Integer.parseInt(entityType);
        OffsetDateTime startTime = parseTime(scheduledStartTime);

        var action = switch (type) {
            case 1, 2 -> {
                if (channelId == null || channelId.isEmpty())
                    throw new IllegalArgumentException("channelId is required for Stage and Voice events");
                GuildChannel channel = guild.getGuildChannelById(channelId);
                if (channel == null) throw new IllegalArgumentException("Channel not found by channelId");
                yield guild.createScheduledEvent(name, channel, startTime);
            }
            case 3 -> {
                if (location == null || location.isEmpty())
                    throw new IllegalArgumentException("location is required for External events");
                if (scheduledEndTime == null || scheduledEndTime.isEmpty())
                    throw new IllegalArgumentException("scheduledEndTime is required for External events");
                yield guild.createScheduledEvent(name, location, startTime, parseTime(scheduledEndTime));
            }
            default -> throw new IllegalArgumentException("entityType must be 1 (Stage), 2 (Voice), or 3 (External)");
        };

        if (description != null && !description.isEmpty()) action.setDescription(description);
        if (type != 3 && scheduledEndTime != null && !scheduledEndTime.isEmpty()) {
            action.setEndTime(parseTime(scheduledEndTime));
        }

        // Validate the rule BEFORE creating anything. Otherwise a bad rule leaves a stray
        // non-recurring event behind that the caller then has to notice and clean up.
        DataObject rule = (recurrenceRule != null && !recurrenceRule.isEmpty())
                ? RecurrenceRule.parse(recurrenceRule, scheduledStartTime)
                : null;
        // Same disagreement the edit path refuses: an event created at one time whose series is
        // anchored at another follows the anchor, or fails the PATCH and leaves a stray one-off.
        if (rule != null && !sameInstant(rule.getString("start", null), scheduledStartTime)) {
            throw new IllegalArgumentException(
                    "scheduledStartTime is " + scheduledStartTime + " but the recurrence rule anchors at "
                            + rule.getString("start", "") + ". They must match. Omit start from the rule to "
                            + "have it default to the event's start time.");
        }

        ScheduledEvent event = action.complete();
        String formatted = formatEvent(event);

        if (rule != null) {
            // JDA's create action has no recurrence setter, so the field is applied as a follow-up
            // PATCH on the event it just made. That leaves a window: local validation cannot
            // predict a transient REST failure or a guild-level rejection, and without cleanup the
            // caller is left with a one-off event they did not ask for, plus a thrown error that
            // invites a retry and a duplicate.
            try {
                patchRaw(guild.getId(), event.getId(), DataObject.empty().put("recurrence_rule", rule));
            } catch (RuntimeException e) {
                try {
                    event.delete().complete();
                } catch (RuntimeException cleanupFailure) {
                    throw new IllegalArgumentException(
                            "Failed to apply the recurrence rule (" + e.getMessage() + ") and could not remove "
                                    + "the event created for it (ID: " + event.getId() + "). Delete it manually.");
                }
                throw new IllegalArgumentException(
                        "Failed to apply the recurrence rule, so the event was not created: " + e.getMessage());
            }
            formatted += "\n  • Recurrence: " + RecurrenceRule.describe(rule);
        }
        return "Created scheduled event:\n" + formatted;
    }

    // The pointer exists because the split is not obvious from here: a caller asked to change an
    // event's picture looks for it on the tool that edits events, and finding nothing concludes
    // the server cannot do it. Naming the other tool is cheaper than the alternative, which is
    // either a wrong answer or the two tools merged.
    @Tool(name = "edit_guild_scheduled_event", description = "Modify details of an existing event or change its status (start, complete, cancel). The cover image is not one of these fields: use set_guild_scheduled_event_image for that.")
    public String editScheduledEvent(
            @ToolParam(description = "Discord server ID", required = false) String guildId,
            @ToolParam(description = "ID of the scheduled event") String eventId,
            @ToolParam(description = "New status: 1=Scheduled, 2=Active (start), 3=Completed, 4=Canceled", required = false) String status,
            @ToolParam(description = "New name", required = false) String name,
            @ToolParam(description = "New description", required = false) String description,
            @ToolParam(description = "New ISO8601 start time. If the event recurs, its recurrence anchor is moved to match, so the series actually changes rather than snapping back. When scheduledEndTime is omitted the end time shifts by the same amount, so the event keeps its current duration.", required = false) String scheduledStartTime,
            @ToolParam(description = "New ISO8601 end time. Optional. Omit it when moving scheduledStartTime and the end is shifted by the same amount automatically, preserving the current duration — supply it only to change how long the event runs.", required = false) String scheduledEndTime,
            @ToolParam(description = "New location (for External events)", required = false) String location,
            @ToolParam(description = RECURRENCE_PARAM, required = false) String recurrenceRule) {

        Guild guild = getGuild(guildId);
        ScheduledEvent event = getEvent(guild, eventId);

        // Read the live event before touching it: JDA cannot tell us whether this is a recurring
        // series, and that changes what a start-time edit means.
        boolean movingStart = scheduledStartTime != null && !scheduledStartTime.isEmpty();
        // Needed only when recurrence is actually in play: to know whether a start move is also a
        // series move, or whether there is a rule to clear. For a plain rename it feeds nothing but
        // an informational line, and a transient failure on this route must not stop an otherwise
        // independent edit from being attempted at all.
        boolean recurrenceRelevant = movingStart
                || (recurrenceRule != null && !recurrenceRule.isEmpty());
        DataObject raw;
        boolean recurrenceReadFailed = false;
        String recurrenceReadError = null;
        try {
            raw = fetchRaw(guild.getId(), event.getId());
        } catch (RuntimeException e) {
            if (recurrenceRelevant) {
                throw new IllegalArgumentException(
                        "Could not read the event's current recurrence, which this edit depends on"
                                + (e.getMessage() == null ? "" : ": " + e.getMessage())
                                + ". Nothing was changed.");
            }
            raw = DataObject.empty();
            recurrenceReadFailed = true;
            recurrenceReadError = e.getMessage();
        }
        DataObject existingRecurrence = RecurrenceRule.of(raw);

        // Validate the recurrence BEFORE anything is persisted. manager.complete() below is not
        // undoable, so parsing afterwards would report failure on a request that had already
        // applied the name/description/time half of the edit.
        boolean clearingRecurrence = isClearRequest(recurrenceRule);
        DataObject newRule = null;
        if (recurrenceRule != null && !recurrenceRule.isEmpty() && !clearingRecurrence) {
            String anchor = movingStart ? scheduledStartTime : raw.getString("scheduled_start_time", null);
            newRule = RecurrenceRule.parse(recurrenceRule, anchor);
            // A rule may carry its own start, which parse() keeps. If that disagrees with the
            // event's start time the series follows the anchor and the event time is ignored —
            // the snap-back this tool promises to prevent. Checked against the effective start
            // whether or not this call is moving it: a recurrence-only edit can drag the anchor
            // away from an unchanged scheduled_start_time just as easily.
            if (!sameInstant(newRule.getString("start", null), anchor)) {
                throw new IllegalArgumentException(
                        "The event starts at " + anchor + " but the recurrence rule anchors at "
                                + newRule.getString("start", "") + ". They must match, or the series would "
                                + "follow the anchor and ignore the event's start time. Omit start from the "
                                + "rule to have it default to the event's start time"
                                + (movingStart ? ", or set scheduledStartTime to match." : "."));
            }
        }
        if (clearingRecurrence && existingRecurrence == null) {
            throw new IllegalArgumentException(
                    "This event is not recurring, so there is no recurrence rule to clear.");
        }

        // Completing or cancelling is irreversible and leaves an event that cannot then be
        // modified. manager.complete() runs before the recurrence PATCH, so this combination would
        // apply the terminal transition, fail the recurrence write, and report overall failure on
        // a change that had already half happened and cannot be undone.
        // Parsed once and reused below. Comparing the raw string here while applying
        // Integer.parseInt later meant "03" or "+3" read as non-terminal to the guard and as
        // COMPLETED to the setter, which is precisely the combination the guard exists to stop.
        Integer statusCode = parseStatus(status);
        boolean terminalStatus = statusCode != null && (statusCode == 3 || statusCode == 4);
        // The implicit anchor move counts too: moving the start of a recurring event triggers a
        // recurrence PATCH even with no recurrenceRule supplied, and that write would land after
        // the terminal transition just the same.
        boolean touchesRecurrence = newRule != null || clearingRecurrence
                || (existingRecurrence != null && movingStart);
        if (terminalStatus && touchesRecurrence) {
            throw new IllegalArgumentException(
                    "Refusing to change recurrence while completing or cancelling this event. The status "
                            + "change cannot be undone and a terminal event cannot then be edited. Note that "
                            + "moving scheduledStartTime on a recurring event also changes its recurrence. "
                            + "Do the recurrence change first, or drop it from this call.");
        }

        OffsetDateTime newEnd = resolveEndTime(raw, scheduledStartTime, scheduledEndTime);

        var manager = event.getManager();
        if (name != null && !name.isEmpty()) manager.setName(name);
        if (description != null && !description.isEmpty()) manager.setDescription(description);
        if (movingStart) manager.setStartTime(parseTime(scheduledStartTime));
        if (newEnd != null) manager.setEndTime(newEnd);
        if (location != null && !location.isEmpty()) manager.setLocation(location);
        if (statusCode != null) {
            manager.setStatus(switch (statusCode) {
                case 1 -> ScheduledEvent.Status.SCHEDULED;
                case 2 -> ScheduledEvent.Status.ACTIVE;
                case 3 -> ScheduledEvent.Status.COMPLETED;
                case 4 -> ScheduledEvent.Status.CANCELED;
                default -> throw new IllegalArgumentException("status must be 1 (Scheduled), 2 (Active), 3 (Completed), or 4 (Canceled)");
            });
        }

        manager.complete();
        StringBuilder result = new StringBuilder("Successfully updated scheduled event: ")
                .append(event.getName()).append(" (ID: ").append(event.getId()).append(")");

        // Everything above is already persisted. The recurrence write below is a separate request
        // and can still fail for reasons validation cannot foresee, so the failure has to say which
        // half landed. Creation can compensate by deleting the event it just made; an edit has
        // nothing equivalent to undo, and the honest report is worth more than a rollback that
        // would itself be a second fallible write.
        String applied = describeApplied(name, description, scheduledStartTime, newEnd, location, statusCode);

        if (clearingRecurrence) {
            patchRecurrence(guild, event, DataObject.empty().putNull("recurrence_rule"), applied);
            result.append("\n  • Recurrence removed. This is now a one-off event.");
        } else if (newRule != null) {
            patchRecurrence(guild, event, DataObject.empty().put("recurrence_rule", newRule), applied);
            result.append("\n  • Recurrence set: ").append(RecurrenceRule.describe(newRule));
        } else if (existingRecurrence != null && movingStart) {
            // A recurring event's series is anchored by
            // recurrence_rule.start, not by scheduled_start_time. Moving only the latter shifts the
            // next occurrence and then the series snaps back to its old time, while the tool
            // reported plain success. Move the anchor with it and say so.
            //
            // withStart rebuilds the rule from writable fields only: the GET that produced
            // existingRecurrence also returns count/end/by_year_day, which Discord owns and
            // rejects on the way back in.
            DataObject moved = RecurrenceRule.withStart(existingRecurrence, scheduledStartTime);
            patchRecurrence(guild, event, DataObject.empty().put("recurrence_rule", moved), applied);
            result.append("\n  • This is a recurring event, so its recurrence anchor was moved to ")
                    .append(scheduledStartTime)
                    .append(" as well. Without that the series would have snapped back to the old time.");
            String before = RecurrenceRule.describe(existingRecurrence);
            String after = RecurrenceRule.describe(moved);
            if (!sameSelectors(existingRecurrence, moved)) {
                // Changing which day a weekly class lands on is a bigger deal than a time shift,
                // and it happened as a side effect of the requested move. Say it loudly.
                result.append("\n  • The new date falls on a different part of the cycle, so the series now runs on a ")
                        .append("different schedule. Was: ").append(before).append(". Now: ").append(after)
                        .append(". Pass an explicit recurrenceRule if that is not what you wanted.");
            } else {
                result.append("\n  • Recurrence is now: ").append(after);
            }
        } else if (recurrenceReadFailed) {
            // listScheduledEvents refuses to let a failed read read as "nothing recurs", and this
            // path must not either: the note below is the one that stops a recurring event from
            // being edited as though it were a one-off.
            // Flagged by its own boolean rather than by the message being non-null: getMessage()
            // can return null, and keying off it made this note vanish entirely, rendering as
            // "does not recur" — the one thing the comment above says this path must never do.
            result.append("\n  • Note: this event's recurrence could not be read")
                    .append(recurrenceReadError == null ? "" : " (" + recurrenceReadError + ")")
                    .append(", so it may be a recurring event that is not reported here.");
        } else if (existingRecurrence != null) {
            result.append("\n  • Note: this is a recurring event (")
                    .append(RecurrenceRule.describe(existingRecurrence))
                    .append("). The recurrence rule was not changed.");
        }
        return result.toString();
    }

    /**
     * Deliberately its own tool rather than an {@code image} parameter on
     * {@code edit_guild_scheduled_event}.
     *
     * <p>That tool is already granted wherever events are managed at all, and it reaches nothing
     * but the Discord API. Adding an image parameter would extend it to the local filesystem
     * without the grant changing, so every deployment that allowed event editing would silently
     * acquire a local-file read. Splitting it keeps the two decisions separate: a deployment can
     * allow event edits and refuse cover uploads.
     *
     * <p>Unverified for recurring events. REVIEW.md records that editing one changes a single
     * occurrence while the series re-anchors, and this PATCHes the same endpoint — so if that
     * applies to {@code image} too, the read-back would show a hash that looks right for a cover
     * that landed somewhere the caller did not mean. Nobody has checked; saying so is cheaper
     * than the reader assuming it was. Said in the {@code @Tool} description as well as here,
     * because a caveat only a maintainer reads cannot act on anything: the description is the
     * only text the model sees, and the success message otherwise reads as confirmation.
     *
     * <p>Takes {@code imageUrl} as well as {@code filePath} for a related reason. With only a
     * local path, the ordinary job — put a poster that is already in Discord onto an event —
     * requires a filesystem grant, and the shortest route to one is pointing
     * {@code DISCORD_MCP_FILE_ROOT} at the download directory, which is exactly the widening the
     * README argues against. A tool whose safe configuration is the inconvenient one gets
     * configured unsafely.
     */
    @Tool(name = "set_guild_scheduled_event_image", description = "Replace a scheduled event's cover image with a PNG or JPEG, from a direct imageUrl OR a local filePath under DISCORD_MCP_FILE_ROOT. Prefer imageUrl: a poster already posted to Discord has a CDN URL, and using it needs no local file at all. Discord displays covers at 5:2 (800x320 recommended) and crops anything else, so crop to 5:2 yourself to control what is kept. Max " + MAX_COVER_MB + " MB — this server's limit, not a documented Discord one. Animation is never shown, so an animated GIF is refused and an animated PNG plays as a still. On a recurring event the effect is unverified: editing one is known to change a single occurrence, so check the series after setting a cover on it.")
    public String setScheduledEventImage(
            @ToolParam(description = "Discord server ID", required = false) String guildId,
            @ToolParam(description = "ID of the scheduled event") String eventId,
            @ToolParam(description = "Direct URL to a PNG or JPEG, e.g. an attachment's CDN link. Needs no filesystem access.", required = false) String imageUrl,
            @ToolParam(description = "Path to a local PNG or JPEG, which must resolve to a file under DISCORD_MCP_FILE_ROOT", required = false) String filePath) {
        // isBlank, not isEmpty: "   " is not a supplied argument, and treating it as one
        // fails later with "File not found at filePath:    ". Matches coverRoot() below.
        boolean hasUrl = imageUrl != null && !imageUrl.isBlank();
        boolean hasPath = filePath != null && !filePath.isBlank();
        if (hasUrl == hasPath) {
            throw new IllegalArgumentException(hasUrl
                    ? "Supply imageUrl or filePath, not both."
                    : "Supply either imageUrl (a direct link, no filesystem access needed) or "
                    + "filePath (a local file under DISCORD_MCP_FILE_ROOT).");
        }

        // Cheap checks first, matching download_attachment: it resolves its root before spending
        // any network call so a misconfigured root fails immediately rather than after 50 MB.
        //
        // The root goes first of all, because it is the only check here that costs nothing at
        // all: a filePath call on a deployment with no upload root should refuse with "Local
        // paths are disabled" without spending a request to get there.
        LocalFileGuard.Root root = hasPath ? coverRoot() : null;
        // Then the ids, which cost nothing. The event is read next and the source after it;
        // what that ordering buys is set out where the event is read.
        //
        // No cached entity is needed: the write below goes through patchRaw, the same raw route
        // this file already uses for every other scheduled-event field. Using JDA's manager here
        // was the deviation, and it dragged in a cache dependency that made the flow the tool
        // description recommends — create an event, then cover it — fail on first try whenever the
        // gateway had not caught up.
        // getGuild, not just a blank check: the gateway-lag argument for bypassing the cache is
        // about which events exist, not about which guilds the bot is in, and the cache is
        // authoritative for the latter. A mistyped guildId is refused here for free rather than
        // after a fetch and a round trip.
        Guild guild = getGuild(guildId);
        String resolvedGuild = guild.getId();
        // The same check the raw routes below make, run here so it costs nothing: a bad id refused
        // now is refused before MAX_COVER_BYTES is fetched or read from disk, rather than after.
        requireSnowflake(eventId, "eventId");

        // The event is established before the source is touched, matching send_file and
        // create_emoji, which resolve their channel first. The source read is the part that
        // reaches out, and RemoteFetchGuard's refusals name the host it could not resolve and the
        // status it got back — so reading the source first let a caller holding this tool probe
        // any public host for reachability and a status code with no real event: a guild the bot
        // is in and any 17-to-19-digit number was enough. The guard bounds the request to public
        // hosts either way, so this ordering is not what makes the fetch safe. It is the
        // difference between a primitive that needs a real target and one that does not.
        //
        // It costs one Discord GET on the ordinary mistake, the wrong file — and that read is the
        // one being made here anyway, moved rather than added.
        //
        // One read, doing two jobs: it establishes the event exists — authoritatively, from
        // Discord rather than from a cache that lags — and it captures the cover being replaced,
        // which is what lets a failed write separate "still the old cover" from "something moved"
        // from "the cover was removed".
        //
        // Fail-closed, not best-effort: it is the existence check, so proceeding without it would
        // mean PATCHing an event that may not be there and losing the one answer that says so.
        String eventName;
        Cover before;
        String terminalState;
        try {
            DataObject current = fetchRaw(resolvedGuild, eventId);
            eventName = current.getString("name", eventId);
            // Read here because it is free here: this response already carries the status, and a
            // cover write on an event that is over is a plausible mistake rather than an exotic
            // one. Used only if the write fails, where it is the one candidate cause this call
            // can actually observe.
            terminalState = terminalStateOf(current);
            // Cover.of, which absorbs an unreadable image field rather than throwing out of this
            // try. The event was read — that is what this call is for — and a cosmetic field that
            // will not parse must not refuse a write the caller is entitled to make. It costs the
            // "Was:" line, which then says so.
            before = Cover.of(current, eventId);
        } catch (ErrorResponseException discordSaidNo) {
            if (discordSaidNo.getErrorResponse() == ErrorResponse.UNKNOWN_SCHEDULED_EVENT) {
                throw new IllegalArgumentException("Scheduled event not found by eventId");
            }
            throw new IllegalArgumentException("Could not read that event before setting its cover"
                    + reason(discordSaidNo) + ". Nothing was changed.");
        } catch (ParsingException malformed) {
            // Discord answered; the answer would not parse. The listing keeps "returned but
            // unparseable" distinct from "not returned" at some length, and collapsing them here
            // would send the reader to check connectivity for a response that arrived.
            throw new IllegalArgumentException("Discord returned that event but the response could"
                    + " not be read" + reason(malformed) + ". Nothing was changed.");
        } catch (RuntimeException unreachable) {
            throw new IllegalArgumentException("Could not reach Discord to read that event before"
                    + " setting its cover" + reason(unreachable) + ". Nothing was changed.");
        }

        // Now the source. Its guards do not depend on running here rather than earlier — the
        // refusals are identical — but the outbound request they make now needs an event that
        // exists. Extracted so those refusals stay testable: reaching them through the tool means
        // getting past the event read, and a mocked JDA cannot serve one.
        // Every refusal from the event read above ends by saying nothing was changed, and these
        // did not — leaving the one stage that now runs after a Discord request silent on the
        // question its siblings all answer. Nothing here is downstream of the write.
        CoverSource read;
        try {
            read = readCoverSource(hasUrl, imageUrl, filePath, root);
        } catch (IllegalArgumentException refused) {
            throw new IllegalArgumentException(andNothingChanged(refused.getMessage()), refused);
        }
        byte[] bytes = read.bytes();
        String source = read.name();
        Icon.IconType type = read.type();

        // Outside the try below, whose catch reports "Sent 1.2 MB of PNG from …". Icon.from only
        // fails on null arguments, unreachable here — but inside the try it would produce a
        // message claiming bytes left the process that never did.
        Icon icon = Icon.from(bytes, type);
        DataObject applied;
        try {
            // patchRaw, not the manager. The PATCH response carries the updated event, so the
            // new cover comes back with the write rather than costing a third request — and
            // nothing here needs JDA's cache, which is what made an event created moments ago
            // impossible to cover until the gateway caught up.
            applied = patchRaw(resolvedGuild, eventId,
                    DataObject.empty().put("image", icon.getEncoding()));
        } catch (RuntimeException e) {
            // Same rule as patchRecurrence above: a thrown request does not prove the change did
            // not happen, since a lost response after Discord applied the image looks identical
            // from here. Read the event back and report what is true rather than asserting an
            // outcome this cannot know.
            //
            // The cause is deliberately not characterised. A size rejection, a missing
            // MANAGE_EVENTS, and a completed or cancelled event all arrive as the same exception,
            // and naming one of them points the caller at the wrong fix. The size and format are
            // context, not a diagnosis.
            //
            // This makes the failure path cost two requests: if the PATCH failed to a rate limit,
            // the read-back goes into the same bucket. Kept anyway — reporting what is true beats
            // guessing, and the alternative is a message that cannot say whether the write took.
            String outcome;
            try {
                outcome = describeOutcome(
                        Cover.of(fetchRaw(resolvedGuild, eventId), eventId), before);
            } catch (RuntimeException unverifiable) {
                outcome = " Could not read the event back, so whether the cover was applied is"
                        + " unknown — check the event before retrying.";
            }
            // Stated as what was observed, not as the diagnosis. The read a moment earlier saw
            // this state; whether Discord refuses covers on a finished event is not something
            // this code has established, and the exception does not say. Naming the observation
            // is what the paragraph above declines to do for the causes it cannot see.
            String state = terminalState == null ? ""
                    : " The event was already " + terminalState + " when this call read it.";
            // "Did not return successfully", not "failed". The request threw; that is all this
            // knows. Discord may have applied the image and lost the response, which is why the
            // read-back above exists — and describeOutcome can come back saying the cover was
            // ADDED or CHANGED during this call. "Setting the cover image failed" above that
            // sentence is the same contradiction the success path had when an unconditional
            // headline sat over "Now: no cover image", and it points the caller at a retry that
            // may overwrite what did land.
            throw new IllegalArgumentException("The cover write did not return successfully"
                    + reason(e) + ". Sent " + FileSizes.format(bytes.length) + " of " + type.name()
                    + " from " + source + "." + state + outcome, e);
        }

        // Read outside the try above, for the same reason Icon.from sits outside it: the write
        // returned, so the change landed, and a response this cannot read is not a failed write —
        // but the catch's first sentence says one.
        //
        // This came from the PATCH response itself, so it is what Discord stored rather than what
        // was sent — no separate read-back, and no window in which someone else's change could be
        // reported as this call's result.
        //
        // It rests on the PATCH returning the modified event, which Discord documents for this
        // endpoint and nothing here has observed: no test can reach a real write, since the
        // mocked JDA fails RestActionImpl's cast first. If that assumption is wrong the failure
        // is loud and immediate rather than subtle — every successful call reports "Now: no cover
        // image", because an absent `image` field is exactly what Cover.of reads as ABSENT. Seeing
        // that on a write that plainly worked means this paragraph is what broke, and the fix is a
        // read-back here rather than anything about the write.
        return describeCoverWrite(eventName, eventId, source, type, bytes.length, before,
                Cover.of(applied, eventId));
    }

    /**
     * What a response established about an event's cover.
     *
     * <p>One value rather than a URL and a flag beside it, so the sentence naming the state and
     * the line printing the URL cannot disagree. Both sides of the write produce one, because both
     * fail the same three ways: the read that captures what was there, and the response that says
     * what is there now.
     *
     * @param url the cover URL, present only in state {@link State#PRESENT}
     */
    record Cover(String url, State state) {

        enum State {
            /** The response carried a cover URL. That is what Discord has. */
            PRESENT,
            /** The response parsed, and the event has no cover at all. */
            ABSENT,
            /** The cover field would not parse, so it establishes nothing about the event. */
            UNKNOWN
        }

        static Cover of(DataObject raw, String eventId) {
            try {
                String url = coverUrlOf(raw, eventId);
                return url == null ? new Cover(null, State.ABSENT) : new Cover(url, State.PRESENT);
            } catch (ParsingException unreadable) {
                // Only this field failed. Whatever else the response carried was read, so this
                // must not stand in for a response that could not be read at all.
                return new Cover(null, State.UNKNOWN);
            }
        }
    }

    /**
     * What a cover write can be said to have achieved.
     *
     * <p>Separated from the call for the reason {@code describeOutcome} was: every line here is a
     * claim, and no test can reach this through a live PATCH. An unconditional headline gives
     * "Set the cover image on X" above "Now: no cover image" — two answers to one question.
     */
    static String describeCoverWrite(String eventName, String eventId, String source,
                                     Icon.IconType type, int sentBytes, Cover before, Cover after) {
        StringBuilder result = new StringBuilder(after.state() == Cover.State.PRESENT
                        // "Set" only when the response showed the cover Discord stored. Accepted
                        // and confirmed are different facts, and this sentence states the second.
                        ? "Set the cover image on " : "Sent the cover image to ")
                .append(eventName).append(" (ID: ").append(eventId).append(")")
                .append("\n  • From: ").append(source)
                .append(" (").append(type.name()).append(", ").append(FileSizes.format(sentBytes)).append(")")
                .append("\n  • Was: ")
                .append(switch (before.state()) {
                    case PRESENT -> before.url();
                    case ABSENT -> "no cover image";
                    // The event was read; its cover field was not. Saying "no cover image" here
                    // would invent the one fact this call failed to establish.
                    case UNKNOWN -> "unknown — the event's previous cover could not be read";
                })
                .append("\n  • Now: ")
                .append(switch (after.state()) {
                    case PRESENT -> after.url();
                    // Absence does not establish a cause. The write was accepted, so the upload
                    // may well have landed and then been removed or replaced by someone else.
                    // "Discord did not keep it" names one explanation and would prompt a retry
                    // that could overwrite a deliberate change.
                    case ABSENT -> "no cover image — check the event before re-uploading";
                    // Not "no cover image": the response said something this could not read, which
                    // establishes nothing about what the event now has.
                    case UNKNOWN -> "unknown — Discord accepted the write, but its response did"
                            + " not carry a readable cover";
                });
        if (after.state() == Cover.State.PRESENT && after.url().equals(before.url())) {
            // An unchanged hash is worth saying out loud: the likeliest cause is uploading the
            // file that was already there, and the call would otherwise read as a successful
            // change. Whether Discord derives the hash from content or mints one per upload is
            // not documented, so this may simply never fire — a branch that stays quiet, not a
            // wrong answer, and the reported before/after URLs are correct either way.
            result.append("\n  • Unchanged: the event's cover hash did not move, so this is"
                    + " the image it already had.");
        }
        return result.toString();
    }

    /**
     * What a failed cover write actually left behind, given the event read back afterwards.
     *
     * <p>Separated from the call so it can be tested: every branch here is a claim about whether a
     * write took effect, this is the block most likely to be reworded into saying the wrong one,
     * and exercising it in place would mean mocking JDA's request construction.
     *
     * @param now    what the read-back established about the cover
     * @param before what the read before the write established about it. The event itself was
     *               read — the call cannot get this far otherwise — but its cover field may not
     *               have been, and then there is nothing to compare against.
     */
    static String describeOutcome(Cover now, Cover before) {
        if (now.state() == Cover.State.UNKNOWN) {
            // The event came back and its cover field did not parse. Nothing about the write
            // follows from that — least of all that it did not take.
            return " The event was read back, but its cover could not be, so whether this call"
                    + " applied is unknown — check the event before retrying.";
        }
        String nowUrl = now.url();
        String beforeUrl = before.url();
        if (before.state() == Cover.State.UNKNOWN) {
            // Every clause below compares against what was there. Without that, the only honest
            // statement is what is there now.
            return nowUrl == null
                    ? " The event has no cover image now. What it had before this call could not"
                    + " be read, so whether that is a change is unknown — check the event."
                    : " The event's cover is now " + nowUrl + ". What it had before this call"
                    + " could not be read, so whether this call set it is unknown — check the"
                    + " event.";
        }
        if (nowUrl == null) {
            // Losing a cover is a larger change than swapping one, so it must not share the
            // wording used for an event that never had a cover at all.
            return beforeUrl != null
                    ? " The event's cover was REMOVED during this call — it had " + beforeUrl
                    + " before and has none now. Check the event rather than re-uploading blind."
                    : " The event currently has no cover image.";
        }
        if (nowUrl.equals(beforeUrl)) {
            return " The event still has the cover it had before this call.";
        }
        if (beforeUrl == null) {
            // Knowable, and asymmetric the other way from a removal: it had none and now has one.
            // "CHANGED" is true but weaker than what the read supports. The concurrent-editor
            // hedge still applies, so it is kept verbatim.
            return " The event's cover was ADDED during this call and is now " + nowUrl
                    + ". That may mean the request applied and only its response was lost, or that"
                    + " something else set it in the meantime — this cannot tell them apart, so"
                    + " check the event rather than re-uploading blind.";
        }
        // The cover moved. The tempting reading is "the write landed and its response was lost",
        // and that is often what happened — but it is not the only thing that produces this. A
        // genuine rejection followed by someone else editing the cover between the two reads looks
        // identical from here, and nothing available correlates the current image with the bytes
        // this call sent. Report the observation and let the caller look, rather than asserting
        // authorship of a change that may not be this one's.
        return " The event's cover CHANGED during this call and is now " + nowUrl
                + ". That may mean the request applied and only its response was lost, or that"
                + " something else changed it in the meantime — this cannot tell them apart, so"
                + " check the event rather than re-uploading blind.";
    }

    /**
     * The one-line cover summary for a listing.
     *
     * <p>Stated once rather than per event: a missing cover is worth surfacing, since it is
     * otherwise invisible and a listing that only ever prints URLs cannot distinguish "has no
     * cover" from "not reported" — but it does not need a line each on a listing with no result
     * cap.
     *
     * <p>Every count is separate because each supports a different claim, and merging any two
     * makes the line assert something it does not know. Events come from JDA's cache and covers
     * from a live REST read, so the two can disagree in both directions and an entry can also be
     * returned without being parseable. Saying "not in the live read" about an event Discord did
     * return, or leaving an event Discord returned out of the incomplete-list count, are each a
     * quiet version of the mistake this whole structure exists to prevent.
     *
     * <p>Extracted and tested for the same reason as {@code describeOutcome}: every clause is a
     * claim about what the reader is looking at, and testing it in place would mean mocking JDA's
     * request construction.
     *
     * @param c          the tally, whose record documents what each count means
     * @param rawKnown   whether the live read succeeded at all
     */
    static String coverCaveat(CoverCounts c, boolean rawKnown) {
        if (!rawKnown) {
            // "In this list", not "below". An empty cache whose live read also failed reaches
            // here, and that listing has no rows under the caveat to point at.
            return "\n(Recurrence and cover images could not be read, so no event in this list is"
                    + " marked as recurring or as having a cover even if it is.)";
        }
        StringBuilder sb = new StringBuilder();
        if (c.coverless() > 0) {
            // Covers are rare, so "N of N" is the ordinary case and its arithmetic says nothing.
            // Kept rather than suppressed: this line is why a stale or absent cover stops being
            // invisible, which is the whole reason the listing reads them. The absolute phrasing
            // needs a read that saw every listed event, or it claims over ones it never saw.
            // unlisted() is deliberately not in this condition, and it is the only bucket left
            // out. "Here" is the rendered list, those events have no row in it, and the clause
            // saying the list is incomplete follows in the same parenthetical. Adding it would
            // suppress a true statement about what was printed.
            if (c.coverless() == c.described() && c.unreadable() == 0 && c.absent() == 0
                    && c.terminal() == 0 && c.unidentifiable() == 0) {
                sb.append("no event here has a cover image");
            } else {
                // The noun counts described, the verb agrees with coverless: "1 of 3 events has
                // no cover image". Taking both from one number gets one of them wrong.
                sb.append(c.coverless()).append(" of ").append(c.described())
                        .append(c.described() == 1 ? " event" : " events")
                        .append(c.coverless() == 1 ? " has" : " have").append(" no cover image");
            }
        }
        if (c.unreadable() > 0) {
            join(sb).append(c.unreadable()).append(c.unreadable() == 1 ? " event was" : " events were")
                    .append(" returned but could not be read, so ")
                    .append(c.unreadable() == 1 ? "its cover is" : "their covers are").append(" unknown");
        }
        if (c.absent() > 0) {
            join(sb).append(c.absent()).append(c.absent() == 1 ? " event was" : " events were")
                    // Hedged when an entry came back with no usable id, because that entry could
                    // be one of these: nothing matches it to a listed event, so "not in the live
                    // read" stops being knowable.
                    // Both halves of the hedge key off absent(), not one off each count. Keying
                    // the noun off unidentifiable() and the pronoun off absent() produced "the
                    // entries with no id may be that one" whenever there were two id-less entries
                    // and one absent event — a sentence that does not parse, and the only
                    // combination of the four that no test reached.
                    .append(c.unidentifiable() > 0
                            ? " not matched to anything in the live read, and the "
                            + (c.unidentifiable() == 1 ? "entry" : "entries") + " with no id may "
                            + (c.absent() == 1 ? "include it" : "be among them") + ", so "
                            : " not in the live read, so ")
                    // Cover and schedule, for the reason the terminal clause states: nothing was
                    // read for these events, so a second clause saying their recurrence "could
                    // not be read" would be two accounts of one event, and the wording reads as a
                    // parse failure rather than as the event never arriving.
                    .append(c.absent() == 1 ? "its cover and schedule are" : "their covers and schedules are")
                    .append(" unknown");
        }
        if (c.terminal() > 0) {
            join(sb).append(c.terminal()).append(c.terminal() == 1 ? " event has" : " events have")
                    // "ended or been cancelled", not "finished": a cancelled event may never have
                    // started, so the row would read Status: CANCELED beside a header calling it
                    // finished.
                    // Hedged for the same reason the absent clause is: an entry that came back
                    // with no usable id might be this very event, so "no longer returns it" stops
                    // being knowable once one exists.
                    .append(c.unidentifiable() > 0
                            ? " ended or been cancelled, and nothing in the live read matched "
                            : " ended or been cancelled, so Discord no longer returns ")
                    .append(c.terminal() == 1 ? "it" : "them")
                    // Comma before the second clause: the hedged form already contains an "and",
                    // and two of them unpunctuated reads as one run-on claim.
                    //
                    // Cover and schedule together, because neither was read and both are missing
                    // from the row for the same reason. Counting these into recurrenceUnreadable
                    // instead gave an ordinary guild — any guild that has run an event — two
                    // clauses about one event, the second saying its recurrence "could not be
                    // read" directly after the first said it was never returned.
                    .append(", and no cover or schedule is shown below for ")
                    .append(c.terminal() == 1 ? "it" : "them");
        }
        if (c.unlisted() > 0) {
            // No cause named. A lagging cache is the likeliest one, but a missing intent, a
            // permission-scoped view and a gateway gap look identical from here, and every other
            // clause in this function is careful not to attribute — describeOutcome will not even
            // claim authorship of a cover change for the same reason.
            join(sb).append("Discord returned ").append(c.unlisted()).append(" event")
                    .append(c.unlisted() == 1 ? "" : "s").append(" not in this list (")
                    // Named, unlike every other clause. The others describe events that have a row
                    // below with an id in it; these have no row at all, so a bare count leaves the
                    // reader knowing something is missing and with no way to reach it — while this
                    // call had the ids in hand.
                    .append(namedIds(c.unlistedIds()))
                    .append("), so the list is incomplete");
        }
        if (c.unidentifiable() > 0) {
            // Its own clause because it belongs to no event. Folding it into unreadable would
            // name an event that cannot be named, and letting it fall through to absent would
            // blame the cache for a malformed response.
            join(sb).append(c.unidentifiable())
                    .append(c.unidentifiable() == 1 ? " entry" : " entries")
                    .append(" could not be read at all, so ")
                    .append(c.unidentifiable() == 1 ? "it is" : "they are")
                    // Not "either of those": this clause emits whenever there are id-less entries,
                    // including when neither neighbouring clause is present, and then "those" has
                    // no antecedent. "Against any event" holds in both shapes, and still does not
                    // contradict the absent clause's hedge that they may be among its events.
                    .append(" not counted against any event");
        }
        if (c.recurrenceUnreadable() > 0) {
            join(sb).append(c.recurrenceUnreadable())
                    .append(c.recurrenceUnreadable() == 1 ? " event's recurrence" : " events' recurrences")
                    .append(" could not be read, so ")
                    .append(c.recurrenceUnreadable() == 1 ? "it shows" : "they show")
                    .append(" no schedule below even if ")
                    .append(c.recurrenceUnreadable() == 1 ? "it recurs" : "they recur");
        }
        return sb.length() == 0 ? "" : "\n(" + sb + ".)";
    }

    private static StringBuilder join(StringBuilder sb) {
        return sb.length() == 0 ? sb : sb.append("; ");
    }

    /** How many ids a caveat will name before it starts counting instead. */
    private static final int MAX_NAMED_IDS = 10;

    /**
     * Ids a caller can act on, bounded, and explicit about any it drops.
     *
     * <p>The listing itself has no result cap, so an unbounded id list is not absurd here — but a
     * cold cache on a busy guild would put a hundred snowflakes in a header that exists to be read
     * at a glance. Ten is enough to act on; the remainder is stated rather than silently cut,
     * which is the difference between a bounded answer and a wrong one.
     */
    private static String namedIds(List<String> ids) {
        if (ids.size() <= MAX_NAMED_IDS) {
            return "IDs: " + String.join(", ", ids);
        }
        return "IDs: " + String.join(", ", ids.subList(0, MAX_NAMED_IDS))
                + ", and " + (ids.size() - MAX_NAMED_IDS) + " more";
    }

    /**
     * An exception's message as a trailing clause, or nothing when it has none.
     *
     * <p>{@code getMessage()} can be null, and concatenating it renders the word "null" into a
     * sentence. {@code editScheduledEvent} already guards this, and a null message once made a
     * whole note vanish elsewhere in this file.
     */
    private static String reason(RuntimeException e) {
        return e.getMessage() == null ? "" : ": " + e.getMessage();
    }

    /** Over, so the live listing no longer carries it and its cover cannot be read from there. */
    private static boolean isTerminal(ScheduledEvent event) {
        return isTerminal(event.getStatus());
    }

    private static boolean isTerminal(ScheduledEvent.Status status) {
        return status == ScheduledEvent.Status.COMPLETED || status == ScheduledEvent.Status.CANCELED;
    }

    /**
     * The event's state when it was read, named only when it is one worth knowing about before
     * blaming a failed write. Null otherwise, the unreadable case included.
     *
     * <p>JDA's own key mapping rather than the integers, so the two places this file decides what
     * "over" means agree by construction.
     */
    static String terminalStateOf(DataObject raw) {
        ScheduledEvent.Status status;
        try {
            status = ScheduledEvent.Status.fromKey(raw.getInt("status", -1));
        } catch (RuntimeException unreadable) {
            // A cosmetic field on the way to a write. Losing it costs a sentence of context, and
            // refusing over it would repeat the mistake the cover field already made here.
            return null;
        }
        return isTerminal(status) ? status.name() : null;
    }

    /** The cover image URL from a raw event object, or null if it has no cover. */
    // Package-private for the same reason as resolveEndTime and coverType: testable without a
    // live event.
    static String coverUrlOf(DataObject raw, String eventId) {
        // Typed check first. getString coerces via toString rather than throwing, so an object or
        // array here would become a hash-shaped nonsense string and be reported as this event's
        // cover — a positive claim from a field that was not readable. Callers already separate
        // "no cover" from "could not read"; this is what puts it on the right side.
        if (raw.hasKey("image") && !raw.isNull("image") && !raw.isType("image", DataType.STRING)) {
            throw new ParsingException("image is not a string for event " + eventId);
        }
        String hash = raw.getString("image", null);
        if (hash == null) {
            return null;
        }
        // Absent means no cover; blank means neither. It is not a hash, so no URL can be built from
        // it — .../{eventId}/.png resolves to nothing — and calling it "no cover image" would be a
        // claim about the event drawn from a field that says nothing.
        if (hash.isBlank()) {
            throw new ParsingException("image is blank for event " + eventId);
        }
        // The same reasoning as isSnowflake on the id beside it: this value is printed into a URL
        // that goes back to a caller, so a slash, a space or a newline in it would not be a broken
        // hash, it would be a different URL. Deliberately looser than "32 hex characters" — the
        // check is against a value that cannot be a hash, not a pin on Discord's current format,
        // which an "a_" prefix already varies.
        if (!hash.chars().allMatch(c -> c == '_' || (c >= '0' && c <= '9')
                || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z'))) {
            throw new ParsingException("image is not a hash for event " + eventId);
        }
        return coverUrl(eventId, hash);
    }

    private static String coverUrl(String eventId, String hash) {
        // JDA's own template, so the CDN host and path stay in one place rather than being spelled
        // out here — and its extension rule too, rather than borrowing the template and then
        // diverging on the one part of it that is conditional. An "a_" hash means animated, which
        // a cover set through this tool can never be; but a hash this did not write, or a
        // Discord-side change, would otherwise produce a URL that 404s everywhere it is printed.
        return String.format(ScheduledEvent.IMAGE_URL, eventId, hash,
                hash.startsWith("a_") ? "gif" : "png");
    }

    /**
     * A refusal with the reassurance its siblings carry, punctuated to match whatever it says.
     *
     * <p>These messages come from two guards with different house styles — one ends its sentences
     * and one does not — so appending blindly produces either a run-on or a double stop.
     *
     * <p>Package-private because it cannot be reached through the tool: the event read runs first
     * and a mocked JDA cannot serve it, so a test driving setScheduledEventImage stops before any
     * source refusal exists to decorate.
     */
    static String andNothingChanged(String refusal) {
        if (refusal == null || refusal.isBlank()) {
            return "Nothing was changed.";
        }
        return refusal.endsWith(".") ? refusal + " Nothing was changed."
                : refusal + ". Nothing was changed.";
    }

    /** Bytes to send, the name to report them by, and the format they turned out to be. */
    record CoverSource(byte[] bytes, String name, Icon.IconType type) {
    }

    /**
     * Read the cover from whichever source the caller supplied.
     *
     * <p>Package-private, and the reason is the same one that keeps {@code coverUrlOf} and
     * {@code coverType} package-private: through the tool these refusals sit behind an event read
     * that a mocked JDA cannot serve, so the only way to assert that {@code imageUrl} really goes
     * through {@link RemoteFetchGuard} — rather than a second {@code openStream} — is to call this
     * directly. That regression is the one REVIEW.md records as already having shipped once.
     */
    static CoverSource readCoverSource(boolean hasUrl, String imageUrl, String filePath,
                                       LocalFileGuard.Root root) {
        // The pairing its caller guarantees, checked rather than assumed. LocalFileGuard grew a
        // null-filePath guard on the principle that shared code cannot rely on every future
        // caller gating first; this is the same case one layer up, in a method made
        // package-private precisely so callers other than the tool can reach it. Without it a
        // null root reaches Path.startsWith and arrives as an NPE.
        if (!hasUrl && root == null) {
            throw new IllegalArgumentException(
                    "filePath needs an upload root, and none was resolved.");
        }
        // Both halves, not one. A null imageUrl reaches URI.create inside the guard and comes
        // back as an NPE, which is not the IllegalArgumentException every other refusal here
        // promises — and the argument for checking the root applies to this exactly as well.
        if (hasUrl && imageUrl == null) {
            throw new IllegalArgumentException("imageUrl was not supplied.");
        }
        String source;
        byte[] bytes;
        try {
            if (hasUrl) {
                // The shared SSRF guard, same as send_file and create_emoji: https only, public
                // host, no redirect following, bounded read. This is the path that needs no
                // filesystem grant, which is why it is offered first — a cover almost always
                // starts as an image already posted to Discord, and requiring it to be staged on
                // disk first is what pushes operators into pointing FILE_ROOT at their download
                // directory.
                bytes = RemoteFetchGuard.fetch(imageUrl, MAX_COVER_BYTES, "cover image");
                source = imageUrl;
            } else {
                LocalFileGuard.ConfinedPath path =
                        LocalFileGuard.resolveWithinRoot(filePath, root, "filePath", "upload");
                bytes = LocalFileGuard.readBounded(path, MAX_COVER_BYTES, "cover image");
                source = path.path().getFileName().toString();
            }
        } catch (LocalFileGuard.TooLargeException | RemoteFetchGuard.TooLargeException e) {
            // The limit alone leaves the caller stuck: an oversized master is the ordinary input
            // here, and the fix is the same crop the display shape needs anyway.
            //
            // Both branches are made to read the same way. RemoteFetchGuard's message is generic
            // ("cover image exceeds the maximum allowed size" — lowercase, no period, no number)
            // while LocalFileGuard's names the limit, so a URL and a path failing for identical
            // reasons produced visibly different errors. The size is stated here either way.
            throw new IllegalArgumentException("Cover image exceeds the "
                    + FileSizes.format(MAX_COVER_BYTES) + " limit."
                    + " Crop it to 5:2 and scale it down first — a cover is displayed at 800x320,"
                    + " so a full-resolution master is both too large and the wrong shape.", e);
        }
        // The format check belongs to reading the source, not to the write: it names the
        // parameter the bytes came from, and that is knowable only here. Refusing a WebP from a
        // CDN link with "filePath is not a PNG" names a parameter the caller did not use.
        return new CoverSource(bytes, source, coverType(bytes, hasUrl ? "imageUrl" : "filePath"));
    }

    /**
     * Identify the format from the bytes, not the file name.
     *
     * <p>An extension is caller-supplied text. Discord rejects a mislabelled body, and JDA's
     * {@code IconType.fromExtension} would happily build a PNG icon around a JPEG, producing a
     * Discord-side error that blames the request rather than the file.
     */
    // Package-private so the format cases can be tested without a live event, matching
    // resolveEndTime above. paramName because this runs on both branches: telling a caller who
    // passed a WebP CDN link that "filePath is not a PNG" names a parameter they did not use, and
    // Discord's own media proxy serves WebP, so that is an ordinary mistake rather than a rare one.
    static Icon.IconType coverType(byte[] bytes, String paramName) {
        if (bytes.length >= 8 && (bytes[0] & 0xFF) == 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G'
                && (bytes[4] & 0xFF) == 0x0D && (bytes[5] & 0xFF) == 0x0A
                && (bytes[6] & 0xFF) == 0x1A && (bytes[7] & 0xFF) == 0x0A) {
            return Icon.IconType.PNG;
        }
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8 && (bytes[2] & 0xFF) == 0xFF) {
            return Icon.IconType.JPEG;
        }
        // GIF is called out by name because it is the plausible mistake: Discord accepts animated
        // avatars and banners elsewhere, but not on scheduled event covers.
        if (bytes.length >= 3 && bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F') {
            throw new IllegalArgumentException(
                    "A GIF's animation is never shown on a scheduled event cover, so this refuses "
                            + "it rather than silently publishing a still frame. Supply a PNG or "
                            + "JPEG.");
        }
        throw new IllegalArgumentException(paramName
                + " is not a PNG or JPEG. Discord accepts only those for event covers.");
    }

    /**
     * The upload root, or a refusal that points at the parameter needing no filesystem.
     *
     * <p>Also where the chained configuration is refused. The README's argument for reusing
     * {@code DISCORD_MCP_FILE_ROOT} rests on the upload root holding only what the operator put
     * there, which stops being true when it is also the directory {@code download_attachment}
     * writes into: a caller can then fetch a file it chose, PNG header and all, and pin it to a
     * permanent unauthenticated URL.
     *
     * <p>Be exact about what this is worth. It is not a boundary: with the roots chained, the
     * same end state is two calls away — {@code download_attachment} writes the file,
     * {@code send_file} posts it to a channel with no format check of its own, and
     * {@code imageUrl} pins the CDN link that comes back. Only separating the directories removes
     * that. What this removes is reaching it by accident, on the one path where a deployment
     * would never see it coming.
     *
     * <p>Refused here rather than at startup, and only on the {@code filePath} branch, so a
     * deployment with the chained config keeps {@code send_file} and {@code imageUrl} working
     * exactly as before. {@code DISCORD_MCP_ALLOW_SHARED_ROOT=true} drops the refusal for a
     * deployment that chained the roots on purpose; see {@link #allowSharedRoot}.
     */
    private LocalFileGuard.Root coverRoot() {
        if (coverFileRoot == null || coverFileRoot.isBlank()) {
            throw new IllegalArgumentException(
                    "Local paths are disabled. Set DISCORD_MCP_FILE_ROOT to the directory this "
                            + "server may read uploads from, or supply imageUrl instead — that "
                            + "needs no filesystem access.");
        }
        LocalFileGuard.Root root =
                LocalFileGuard.resolveRoot(coverFileRoot, "DISCORD_MCP_FILE_ROOT");
        if (sharedRootAllowed()) {
            // Opted in, so where downloads go is no longer this method's business and there is
            // nothing below worth running.
            return root;
        }
        if (downloadRoot == null || downloadRoot.isBlank()) {
            // download_attachment writes nowhere, so there is nothing to collide with. Gated here
            // rather than left to the catch below: an unset variable is this method's ordinary
            // case, and the empty string resolves to the process's working directory, which would
            // refuse every upload root beneath it — including the layout the README recommends.
            return root;
        }
        LocalFileGuard.Root downloads;
        try {
            downloads = LocalFileGuard.resolveRoot(downloadRoot, "DISCORD_MCP_DOWNLOAD_ROOT");
        } catch (RuntimeException downloadsUnusable) {
            // Set to something that does not resolve: a missing directory, an unparseable path.
            // Nothing is being written there either, so there is still nothing to collide with,
            // and a broken download root is download_attachment's to report, not this tool's.
            return root;
        }
        // The shared predicate, which the startup warning uses too. Containment either way, not
        // equality: downloads written inside the upload root are readable from it just as surely,
        // and an upload root inside the downloads directory is the same arrangement seen from the
        // other end.
        if (LocalFileGuard.overlaps(root, downloads)) {
            throw new IllegalArgumentException(
                    "DISCORD_MCP_FILE_ROOT and DISCORD_MCP_DOWNLOAD_ROOT overlap, so this server "
                            + "would read covers out of a directory it also writes downloads "
                            + "into — a file a caller chose, with a PNG header it also chose, "
                            + "pinned to a permanent public URL. Point them at separate "
                            + "directories, or supply imageUrl, which needs no filesystem access. "
                            + "Set DISCORD_MCP_ALLOW_SHARED_ROOT=true if one shared media "
                            + "directory is deliberate.");
        }
        return root;
    }

    /**
     * Whether {@code DISCORD_MCP_ALLOW_SHARED_ROOT} is set to exactly {@code true}.
     *
     * <p>{@code FileRootStartupCheck} parses the same variable the same way. Two readings rather
     * than one shared helper because the alternative is a public method on {@link LocalFileGuard}
     * that has nothing to do with confining a path; the strictness is what keeps them from
     * drifting, and both are tested against the values that must not enable it.
     */
    private boolean sharedRootAllowed() {
        return allowSharedRoot != null && allowSharedRoot.trim().equalsIgnoreCase("true");
    }

    private String listOccurrences(String guildId, String eventId, String from, String to) {
        Instant first = parseTime(from).toInstant();
        Instant last = parseTime(to).toInstant();
        if (!last.isAfter(first) || Duration.between(first, last).compareTo(Duration.ofDays(31)) > 0) {
            throw new IllegalArgumentException("Occurrence window must be positive and no longer than 31 days");
        }

        String guild = getGuild(guildId).getId();
        DataObject event = fetchOccurrenceEvent(guild, eventId);
        DataObject rule = RecurrenceRule.of(event);
        if (rule == null) {
            throw new IllegalArgumentException("Scheduled event is not recurring");
        }
        WeeklyOccurrences weekly = weeklyOccurrences(rule);
        DataArray exceptions = occurrenceExceptions(event);
        Set<Instant> overridden = new HashSet<>();
        Set<Instant> displayed = new HashSet<>();
        Set<Instant> conflictingOriginalStarts = new TreeSet<>();
        List<Occurrence> matches = new ArrayList<>();
        for (int i = 0; i < exceptions.length(); i++) {
            DataObject exception = exceptions.getObject(i);
            Instant original = checkedOriginalOccurrenceStart(event, exception);
            Instant effective;
            try {
                effective = effectiveOccurrenceStart(exception, original);
            } catch (ParsingException | IllegalArgumentException unreadable) {
                throw new IllegalStateException("Discord returned an unreadable displayed start for original start "
                        + original + "; could not place the exception in the lookup window", unreadable);
            }
            boolean withinWindow = !effective.isBefore(first) && effective.isBefore(last);
            if (!overridden.add(original)) {
                // Either entry appearing in the window makes the match ambiguous, in either order.
                if (withinWindow || displayed.contains(original)) {
                    throw new IllegalStateException("Discord returned conflicting exceptions for original start " + original
                            + " in lookup window [" + first + ", " + last + ")");
                }
                if (!original.isBefore(first) && original.isBefore(last) && weekly.contains(original)) {
                    conflictingOriginalStarts.add(original);
                }
            }
            if (withinWindow) {
                displayed.add(original);
                matches.add(new Occurrence(original, effective, exception.getBoolean("is_canceled"),
                        weekly.contains(original)));
            }
        }

        long firstIndex = Math.max(0, Duration.between(weekly.anchor(), first).getSeconds() / weekly.periodSeconds());
        for (Instant start = weekly.anchor().plusSeconds(firstIndex * weekly.periodSeconds());
                start.isBefore(last) && weekly.contains(start); start = start.plusSeconds(weekly.periodSeconds())) {
            if (!start.isBefore(first) && !overridden.contains(start)) {
                matches.add(new Occurrence(start, start, false, true));
            }
        }
        DataArray occurrences = DataArray.empty();
        int maxResults = 31;
        matches.stream().sorted(Comparator.comparing(Occurrence::effective).thenComparing(Occurrence::original))
                .limit(maxResults)
                .forEach(match -> occurrences.add(DataObject.empty()
                        .put("originalScheduledStartTime", match.original().toString())
                        .put("effectiveScheduledStartTime", match.effective().toString())
                        .put("canceled", match.canceled())
                        .put("matchesCurrentRecurrence", match.matchesCurrentRecurrence())));
        DataObject result = DataObject.empty().put("guildId", guild).put("eventId", eventId)
                .put("seriesScheduled", event.getInt("status", -1) == 1)
                .put("occurrences", occurrences);
        if (!conflictingOriginalStarts.isEmpty()) {
            DataArray starts = DataArray.empty();
            conflictingOriginalStarts.stream().map(Instant::toString).forEach(starts::add);
            result.put("conflictingOriginalStartTimes", starts);
            result.put("occurrenceConflictWarning", "Conflicting exceptions move these original starts out of the window. "
                    + "Resolve the duplicate exceptions in Discord before canceling any of these dates.");
        }
        if (matches.size() > maxResults) {
            result.put("omittedOccurrenceCount", matches.size() - maxResults);
        }
        return result.toString();
    }

    private record Occurrence(Instant original, Instant effective, boolean canceled, boolean matchesCurrentRecurrence) {}

    @Tool(name = "cancel_guild_scheduled_event_occurrence",
            description = "Cancel one weekly occurrence, or a date with an existing recurrence exception")
    public String cancelScheduledEventOccurrence(
            @ToolParam(description = "Discord server ID", required = false) String guildId,
            @ToolParam(description = "Recurring scheduled event ID") String eventId,
            @ToolParam(description = "Exact original start before any reschedule, as ISO 8601 with an offset. Weekly rules follow the UTC anchor")
            String originalScheduledStartTime) {
        String guild = getGuild(guildId).getId();
        requireSnowflake(eventId, "eventId");
        if (originalScheduledStartTime == null) {
            throw new IllegalArgumentException("originalScheduledStartTime is required");
        }
        Instant start = parseTime(originalScheduledStartTime).toInstant();
        if (start.getNano() % 1_000_000 != 0) {
            throw new IllegalArgumentException("Occurrence start must have millisecond precision or less");
        }

        DataObject before = fetchOccurrenceEvent(guild, eventId);
        DataObject rule = RecurrenceRule.of(before);
        if (rule == null) {
            throw new IllegalArgumentException("Scheduled event is not recurring");
        }
        DataObject exception = findOccurrenceException(before, start);
        if (exception != null && exception.getBoolean("is_canceled")) {
            return occurrenceResult("already_canceled", before, exception, start).toString();
        }
        if (exception == null) {
            validateWeeklyOccurrence(rule, start);
        }
        int status = before.getInt("status", -1);
        if (status == -1) {
            throw new IllegalStateException("Discord did not return a readable scheduled event status");
        }
        // The exception write has only been verified against a scheduled series.
        if (status != 1) {
            throw new IllegalArgumentException("The series must be scheduled (status 1). Discord returned status " + status);
        }
        Instant effectiveStart = exception == null ? start : effectiveOccurrenceStart(exception, start);
        if (!effectiveStart.isAfter(Instant.now())) {
            throw new IllegalArgumentException("Only future occurrences can be canceled");
        }

        DataObject body = DataObject.empty().put("is_canceled", true);
        try {
            writeOccurrenceException(guild, eventId, start, exception, body);
        } catch (RuntimeException writeFailure) {
            // Discord may have saved the exception before the connection failed.
            return verifyOccurrenceCancellation(guild, eventId, start, rule, writeFailure);
        }
        return verifyOccurrenceCancellation(guild, eventId, start, rule, null);
    }

    @Tool(name = "reschedule_guild_scheduled_event_occurrence",
            description = "Move one future occurrence without changing the series. Use the original start from the occurrence lookup.")
    public String rescheduleScheduledEventOccurrence(
            @ToolParam(description = "Discord server ID", required = false) String guildId,
            @ToolParam(description = "Recurring scheduled event ID") String eventId,
            @ToolParam(description = "Original start before any reschedule, ISO 8601 with offset") String originalScheduledStartTime,
            @ToolParam(description = "New start, ISO 8601 with offset") String scheduledStartTime,
            @ToolParam(description = "New end, ISO 8601 with offset. Omit to preserve duration", required = false) String scheduledEndTime) {
        String guild = getGuild(guildId).getId();
        requireSnowflake(eventId, "eventId");
        Instant original = occurrenceTime(originalScheduledStartTime);
        Instant newStart = occurrenceTime(scheduledStartTime);
        DataObject event = fetchOccurrenceEvent(guild, eventId);
        DataObject rule = RecurrenceRule.of(event);
        if (rule == null || event.getInt("status", -1) != 1) {
            throw new IllegalArgumentException("The event must be a scheduled recurring series");
        }
        DataObject exception = findOccurrenceException(event, original);
        if (exception == null) {
            validateWeeklyOccurrence(rule, original);
        } else if (exception.getBoolean("is_canceled")) {
            throw new IllegalArgumentException("A canceled occurrence cannot be rescheduled");
        }
        Instant oldStart = exception == null ? original : effectiveOccurrenceStart(exception, original);
        Instant oldEnd = effectiveOccurrenceEnd(event, exception, oldStart);
        Instant newEnd = scheduledEndTime != null ? occurrenceTime(scheduledEndTime)
                : oldEnd == null ? null : newStart.plus(Duration.between(oldStart, oldEnd));
        if (newEnd != null && !newEnd.isAfter(newStart)) {
            throw new IllegalArgumentException("Occurrence end must be after the start");
        }
        if (newStart.equals(oldStart) && java.util.Objects.equals(newEnd, oldEnd)) {
            return occurrenceChangeReceipt("unchanged", event, original, newStart, newEnd, rule, null);
        }
        Instant now = Instant.now();
        if (!oldStart.isAfter(now) || !newStart.isAfter(now)) {
            throw new IllegalArgumentException("Both the current and new occurrence times must be in the future");
        }

        DataObject body = DataObject.empty().put("scheduled_start_time", newStart.toString());
        if (newEnd != null) {
            body.put("scheduled_end_time", newEnd.toString());
        }
        RuntimeException writeFailure = null;
        try {
            writeOccurrenceException(guild, eventId, original, exception, body);
        } catch (RuntimeException failure) {
            writeFailure = failure;
        }

        DataObject readback;
        try {
            readback = fetchOccurrenceEvent(guild, eventId);
            DataObject saved = findOccurrenceException(readback, original);
            if (saved != null && !saved.getBoolean("is_canceled")
                    && newStart.equals(effectiveOccurrenceStart(saved, original))
                    && java.util.Objects.equals(newEnd, effectiveOccurrenceEnd(readback, saved, newStart))) {
                return occurrenceChangeReceipt("rescheduled", readback, original, newStart, newEnd, rule, writeFailure);
            }
        } catch (RuntimeException readFailure) {
            if (writeFailure != null) {
                readFailure.addSuppressed(writeFailure);
            }
            String writeReason = writeFailure == null ? "" : " Write error" + reason(writeFailure) + ".";
            throw new IllegalStateException("Could not verify the occurrence move." + writeReason
                    + " Check its original start before retrying.", readFailure);
        }
        String writeReason = writeFailure == null ? "" : " Write error" + reason(writeFailure) + ".";
        throw new IllegalStateException("Discord readback did not show the requested occurrence move." + writeReason,
                writeFailure);
    }

    @Tool(name = "list_guild_scheduled_event_occurrence_users",
            description = "List interested users for an existing recurring event exception, identified by its original start")
    public String listScheduledEventOccurrenceUsers(
            @ToolParam(description = "Discord server ID", required = false) String guildId,
            @ToolParam(description = "Recurring scheduled event ID") String eventId,
            @ToolParam(description = "Original ISO 8601 start before a reschedule") String originalScheduledStartTime,
            @ToolParam(description = "Maximum users, 1 to 100 (default 25)", required = false) Integer limit,
            @ToolParam(description = "Get users after this user ID", required = false) String after) {
        String guild = getGuild(guildId).getId();
        int size = DiscordRest.pageSize(limit);
        Instant original = occurrenceTime(originalScheduledStartTime);
        DataObject exception = findOccurrenceException(fetchOccurrenceEvent(guild, eventId), original);
        if (exception == null) {
            throw new IllegalArgumentException("No exception exists for this occurrence");
        }
        // Operation list_guild_scheduled_event_exception_users in Discord's preview OpenAPI spec.
        // GET /guilds/{guild_id}/scheduled-events/{guild_scheduled_event_id}/{guild_scheduled_event_exception_id}/users
        // See the pinned route reference in docs/discord-api-parity.md.
        Route.CompiledRoute route = DiscordRest.route(Method.GET,
                "guilds/{guild_id}/scheduled-events/{event_id}/{exception_id}/users",
                guild, eventId, exception.getString("event_exception_id"));
        route = after == null || after.isBlank() ? route.withQueryParams("limit", Integer.toString(size))
                : route.withQueryParams("limit", Integer.toString(size), "after", DiscordSnowflake.canonicalize(after));
        return DiscordRest.request(jda, route, null);
    }

    @Tool(name = "restore_guild_scheduled_event_occurrence",
            description = "Remove a future occurrence exception. If its original date still matches the weekly rule, it returns to that date.")
    public String restoreScheduledEventOccurrence(
            @ToolParam(description = "Discord server ID", required = false) String guildId,
            @ToolParam(description = "Recurring scheduled event ID") String eventId,
            @ToolParam(description = "Original ISO 8601 start before a reschedule") String originalScheduledStartTime) {
        String guild = getGuild(guildId).getId();
        Instant original = occurrenceTime(originalScheduledStartTime);
        DataObject event = fetchOccurrenceEvent(guild, eventId);
        DataObject rule = RecurrenceRule.of(event);
        if (rule == null || event.getInt("status", -1) != 1 || !original.isAfter(Instant.now())) {
            throw new IllegalArgumentException("The date must be future and the series must be scheduled");
        }
        DataObject exception = findOccurrenceException(event, original);
        if (exception == null) {
            validateWeeklyOccurrence(rule, original);
            return occurrenceChangeReceipt("unchanged", event, original, original,
                    effectiveOccurrenceEnd(event, null, original), rule, null);
        }
        if (!effectiveOccurrenceStart(exception, original).isAfter(Instant.now())) {
            throw new IllegalArgumentException("The override has already started");
        }
        Route.CompiledRoute route = DiscordRest.route(Method.DELETE,
                "guilds/{guild_id}/scheduled-events/{event_id}/exceptions/{exception_id}",
                guild, eventId, exception.getString("event_exception_id"));
        RuntimeException writeFailure = null;
        try {
            DiscordRest.request(jda, route, null);
        } catch (RuntimeException failure) {
            writeFailure = failure;
        }
        DataObject readback;
        DataObject remaining;
        try {
            readback = fetchOccurrenceEvent(guild, eventId);
            remaining = findOccurrenceException(readback, original);
        } catch (RuntimeException readFailure) {
            if (writeFailure != null) {
                readFailure.addSuppressed(writeFailure);
            }
            String writeNote = writeFailure == null ? "" : " Write error" + reason(writeFailure) + ".";
            throw new IllegalStateException("Could not verify occurrence restore" + reason(readFailure) + "."
                    + writeNote + " Check its original start before retrying.", readFailure);
        }
        if (remaining != null) {
            String writeNote = writeFailure == null ? "" : " Write error" + reason(writeFailure) + ".";
            throw new IllegalStateException("Discord readback still shows an exception for this occurrence."
                    + writeNote, writeFailure);
        }
        boolean returnsToSchedule = followsWeeklyRule(RecurrenceRule.of(readback), original);
        if (!returnsToSchedule) {
            return occurrenceChangeReceipt("override_removed", readback, original, null, null, rule, writeFailure);
        }
        return occurrenceChangeReceipt("restored", readback, original, original,
                effectiveOccurrenceEnd(readback, null, original), rule, writeFailure);
    }

    private boolean followsWeeklyRule(DataObject rule, Instant start) {
        if (rule == null) {
            return false;
        }
        try {
            return weeklyOccurrences(rule).contains(start);
        } catch (IllegalArgumentException unsupportedRule) {
            return false;
        }
    }

    private Instant occurrenceTime(String timestamp) {
        if (timestamp == null) {
            throw new IllegalArgumentException("Occurrence start is required");
        }
        Instant value = parseTime(timestamp).toInstant();
        if (value.getNano() % 1_000_000 != 0) {
            throw new IllegalArgumentException("Occurrence times must have millisecond precision or less");
        }
        return value;
    }

    private Instant effectiveOccurrenceEnd(DataObject event, DataObject exception, Instant effectiveStart) {
        String override = exception == null ? null : exception.getString("scheduled_end_time", null);
        if (override != null) {
            return parseTime(override).toInstant();
        }
        String seriesEnd = event.getString("scheduled_end_time", null);
        if (seriesEnd == null) {
            return null;
        }
        Instant seriesStart = parseTime(event.getString("scheduled_start_time")).toInstant();
        return effectiveStart.plus(Duration.between(seriesStart, parseTime(seriesEnd).toInstant()));
    }

    private String occurrenceChangeReceipt(String status, DataObject event, Instant original, Instant start,
                                           Instant end, DataObject oldRule, RuntimeException writeFailure) {
        DataObject receipt = DataObject.empty().put("status", status).put("eventId", event.getString("id"))
                .put("originalScheduledStartTime", original.toString())
                .put("effectiveScheduledStartTime", start == null ? null : start.toString())
                .put("effectiveScheduledEndTime", end == null ? null : end.toString())
                .put("seriesConfirmedUnchanged", event.getInt("status", -1) == 1
                        && event.isType("recurrence_rule", DataType.OBJECT)
                        && event.getObject("recurrence_rule").toMap().equals(oldRule.toMap()));
        if (writeFailure != null) {
            receipt.put("writeConfirmed", false).put("writeWarning",
                    "Discord showed the requested state after a write error" + reason(writeFailure));
        }
        return receipt.toString();
    }

    private void writeOccurrenceException(String guildId, String eventId, Instant original,
                                          DataObject exception, DataObject body) {
        String path = "guilds/{guild_id}/scheduled-events/{event_id}/exceptions";
        Route.CompiledRoute route = exception == null
                ? Route.custom(Method.POST, path).compile(guildId, eventId)
                : Route.custom(Method.PATCH, path + "/{exception_id}").compile(
                        guildId, eventId, requireSnowflake(exception.getString("event_exception_id"), "exceptionId"));
        if (exception == null) {
            body.put("original_scheduled_start_time", original.toString());
        }
        new RestActionImpl<Void>(jda, route, body, (response, request) -> null).complete();
    }

    private DataObject fetchOccurrenceEvent(String guildId, String eventId) {
        DataObject event = fetchRaw(guildId, eventId);
        if (!eventId.equals(event.getString("id", null))
                || !guildId.equals(event.getString("guild_id", null))) {
            throw new IllegalStateException("Could not read the requested scheduled event");
        }
        return event;
    }

    private DataObject findOccurrenceException(DataObject event, Instant start) {
        DataArray exceptions = occurrenceExceptions(event);
        DataObject match = null;
        for (int i = 0; i < exceptions.length(); i++) {
            DataObject exception = exceptions.getObject(i);
            if (checkedOriginalOccurrenceStart(event, exception).equals(start)) {
                if (match != null) {
                    throw new IllegalStateException("Discord returned duplicate exceptions for this occurrence");
                }
                match = exception;
            }
        }
        return match;
    }

    private DataArray occurrenceExceptions(DataObject event) {
        if (!event.isType("guild_scheduled_event_exceptions", DataType.ARRAY)) {
            throw new IllegalStateException("Discord did not return the event's occurrence exceptions");
        }
        return event.getArray("guild_scheduled_event_exceptions");
    }

    private Instant checkedOriginalOccurrenceStart(DataObject event, DataObject exception) {
        if (!event.getString("id").equals(exception.getString("event_id"))) {
            throw new IllegalStateException("Discord returned an exception for a different scheduled event");
        }
        return originalOccurrenceStart(exception);
    }

    private Instant originalOccurrenceStart(DataObject exception) {
        String explicit = exception.getString("original_scheduled_start_time", null);
        if (explicit != null) {
            return parseTime(explicit).toInstant();
        }
        // Discord encodes the original start, even after a move, in the exception snowflake.
        String id = requireSnowflake(exception.getString("event_exception_id"), "exceptionId");
        return TimeUtil.getTimeCreated(Long.parseUnsignedLong(id)).toInstant();
    }

    private Instant effectiveOccurrenceStart(DataObject exception, Instant originalStart) {
        String effective = exception.getString("scheduled_start_time", null);
        return effective == null ? originalStart : parseTime(effective).toInstant();
    }

    private void validateWeeklyOccurrence(DataObject rule, Instant start) {
        if (!weeklyOccurrences(rule).contains(start)) {
            throw new IllegalArgumentException("originalScheduledStartTime does not match the weekly recurrence."
                    + " For a rescheduled occurrence, use its original start before it was moved.");
        }
    }

    private WeeklyOccurrences weeklyOccurrences(DataObject rule) {
        int interval = rule.getInt("interval", 1);
        if (rule.getInt("frequency") != RecurrenceRule.WEEKLY || interval < 1 || interval > 2
                || List.of("by_n_weekday", "by_month", "by_month_day", "by_year_day").stream()
                        .anyMatch(key -> rule.hasKey(key) && !rule.isNull(key) && rule.getArray(key).length() > 0)) {
            throw new IllegalArgumentException("This occurrence lookup only supports weekly series");
        }
        Instant anchor = parseTime(rule.getString("start")).toInstant();
        if (rule.hasKey("by_weekday") && !rule.isNull("by_weekday")) {
            DataArray weekdays = rule.getArray("by_weekday");
            if (weekdays.length() > 0 && (weekdays.length() != 1
                    || weekdays.getInt(0) != anchor.atOffset(ZoneOffset.UTC).getDayOfWeek().getValue() - 1)) {
                throw new IllegalArgumentException("Unsupported weekly recurrence weekday");
            }
        }

        String end = rule.getString("end", null);
        return new WeeklyOccurrences(anchor, Duration.ofDays(7L * interval).getSeconds(),
                end == null ? null : parseTime(end).toInstant(),
                rule.hasKey("count") && !rule.isNull("count") ? rule.getInt("count") : null);
    }

    private record WeeklyOccurrences(Instant anchor, long periodSeconds, Instant end, Integer count) {
        boolean contains(Instant start) {
            Duration elapsed = Duration.between(anchor, start);
            return !elapsed.isNegative() && elapsed.getNano() == 0 && elapsed.getSeconds() % periodSeconds == 0
                    && (end == null || !start.isAfter(end))
                    && (count == null || elapsed.getSeconds() / periodSeconds < count);
        }
    }

    private String verifyOccurrenceCancellation(String guildId, String eventId, Instant start,
                                                DataObject originalRule, RuntimeException failure) {
        try {
            DataObject event = fetchOccurrenceEvent(guildId, eventId);
            DataObject saved = findOccurrenceException(event, start);
            if (saved != null && saved.getBoolean("is_canceled")) {
                DataObject result = occurrenceResult("canceled", event, saved, start);
                boolean seriesConfirmed = event.getInt("status", -1) == 1
                        && event.isType("recurrence_rule", DataType.OBJECT)
                        && event.getObject("recurrence_rule").toMap().equals(originalRule.toMap());
                result.put("seriesConfirmedUnchanged", seriesConfirmed);
                if (!seriesConfirmed) {
                    result.put("seriesWarning", "The occurrence is canceled, but Discord did not confirm "
                            + "that the series is still scheduled with the same recurrence rule.");
                }
                if (failure != null) {
                    result.put("writeConfirmed", false);
                }
                return result.toString();
            }
        } catch (RuntimeException readFailure) {
            String writeReason = failure == null ? "" : " Write error" + reason(failure) + ".";
            throw new IllegalStateException("Could not verify occurrence cancellation" + reason(readFailure) + "."
                    + writeReason + " Recheck the same original start before retrying.", readFailure);
        }
        if (failure != null) {
            throw new IllegalStateException("Discord readback shows the occurrence was not canceled. Write error"
                    + reason(failure) + ".", failure);
        }
        throw new IllegalStateException("Discord accepted the write but readback did not show the occurrence canceled.");
    }

    private DataObject occurrenceResult(String status, DataObject event, DataObject canceled, Instant start) {
        Instant effective = effectiveOccurrenceStart(canceled, start);
        DataObject result = DataObject.empty().put("status", status).put("eventId", event.getString("id"))
                .put("originalScheduledStartTime", start.toString());
        if (!effective.equals(start)) {
            result.put("effectiveScheduledStartTime", effective.toString());
        }
        DataArray exceptions = event.getArray("guild_scheduled_event_exceptions");
        for (int i = 0; i < exceptions.length(); i++) {
            DataObject other = exceptions.getObject(i);
            if (!other.getBoolean("is_canceled") && effective.equals(
                    effectiveOccurrenceStart(other, originalOccurrenceStart(other)))) {
                result.put("warning", "Another occurrence is still scheduled at " + effective);
                break;
            }
        }
        return result;
    }

    @Tool(name = "delete_guild_scheduled_event", description = "Permanently delete a scheduled event")
    public String deleteScheduledEvent(
            @ToolParam(description = "Discord server ID", required = false) String guildId,
            @ToolParam(description = "ID of the scheduled event") String eventId) {

        Guild guild = getGuild(guildId);
        ScheduledEvent event = getEvent(guild, eventId);
        String eventName = event.getName();
        event.delete().complete();
        return "Successfully deleted scheduled event: " + eventName + " (ID: " + eventId + ")";
    }

    @Tool(name = "list_guild_scheduled_events", description = "List active and scheduled events with recurrence and covers. Supply eventId alone for event details, or add from and to to list one weekly series by displayed start, including moved and canceled dates. Use the original start to target a write. Clarify ambiguous, omitted, or off-rule matches before writing. Dates in conflictingOriginalStartTimes cannot be canceled until their duplicate exceptions are resolved.")
    public String listScheduledEvents(
            @ToolParam(description = "Discord server ID", required = false) String guildId,
            @ToolParam(description = "Whether to include interested user count in the server-wide list (default true)", required = false) String withUserCount,
            @ToolParam(description = "Event ID for details or a recurring occurrence view", required = false) String eventId,
            @ToolParam(description = "Occurrence window start, inclusive, as ISO 8601 with an offset", required = false) String from,
            @ToolParam(description = "Occurrence window end, exclusive, as ISO 8601 with an offset, up to 31 days after the start", required = false) String to) {
        if (from != null || to != null) {
            if (eventId == null || eventId.isBlank() || from == null || from.isBlank() || to == null || to.isBlank()) {
                throw new IllegalArgumentException("Supply eventId, from, and to together for the occurrence view");
            }
            return listOccurrences(guildId, eventId, from, to);
        }
        if (eventId != null && !eventId.isBlank()) {
            return scheduledEventDetails(getGuild(guildId).getId(), eventId);
        }

        Guild guild = getGuild(guildId);
        List<ScheduledEvent> events = guild.getScheduledEvents();

        boolean includeUserCount = withUserCount == null || withUserCount.isEmpty() || Boolean.parseBoolean(withUserCount);

        // One raw list call so recurrence is visible here. Without it a weekly class and a one-off
        // look identical, which is how a recurring event gets edited as though it were not one.
        //
        // The same response also carries the cover image hash, which is read here rather than from
        // ScheduledEvent.getImageUrl() for two reasons: it costs nothing extra, and it is live. A
        // cover changed out of band is exactly the case this listing needs to be right about, and
        // that is the case where JDA's cached entity is stale.
        // The rendered text, not the DataObject. RecurrenceRule.of checks only the top-level
        // shape, so a malformed by_weekday survives it and RecurrenceRule.describe throws. Rendered
        // inside the per-entry guard, that costs one event its schedule line and reaches the
        // recurrenceUnreadable caveat; rendered at display time it would take the listing down.
        // One REST call per listing, including on a guild with nothing cached — where this used
        // to return immediately. Deliberate, and worth naming against REVIEW.md's "no unmetered
        // call patterns": it is one bounded call through JDA's limiter, and it buys the ability to
        // say "none" only when something established it.
        //
        // The per-entry reading lives in LiveEventDetails so it can be tested without driving a
        // RestActionImpl. That is the half where the mistakes were, and every test of the counts
        // and the caveat builds its input by hand — so a wiring error here would leave them green.
        // The whole array goes across, elements included: converting them here first put one
        // getObject per entry outside every per-entry guard, so a single non-object element threw
        // past them and discarded the entries that had already been read.
        LiveEventDetails details;
        boolean rawKnown = false;
        try {
            details = LiveEventDetails.read(fetchRawList(guild.getId()));
            rawKnown = true;
        } catch (RuntimeException e) {
            // Recurrence and cover detail are enhancements to this listing, not its purpose, so
            // losing them must not turn a working list call into a failure. They must not silently
            // read as "nothing recurs" and "no covers" either — that is indistinguishable from the
            // real thing, and the whole point of reporting a missing cover is that its absence is
            // information.
            details = LiveEventDetails.unread();
        }
        return renderListing(events, details, rawKnown, includeUserCount);
    }

    private String scheduledEventDetails(String guildId, String eventId) {
        DataObject event = fetchOccurrenceEvent(guildId, eventId);
        LiveEventDetails details = LiveEventDetails.read(DataArray.empty().add(event));
        event.put("statusName", ScheduledEvent.Status.fromKey(event.getInt("status", -1)).name());
        event.put("entityTypeName", ScheduledEvent.Type.fromKey(event.getInt("entity_type", -1)).name());
        if (details.described().contains(eventId)) {
            event.put("coverUrl", details.covers().get(eventId));
        }
        if (details.recurrenceFailed().contains(eventId)) {
            event.put("recurrenceDescription", "Discord returned an unreadable recurrence rule");
        } else {
            event.put("recurrenceDescription", details.rules().get(eventId));
        }
        return event.toString();
    }

    /**
     * Compose the header, the caveat and the rows from one live read.
     *
     * <p>Package-private because nothing else could reach it. {@code RestActionImpl} casts its
     * {@code JDA} to {@code JDAImpl}, so a mocked one cannot serve {@code fetchRawList} and every
     * test that drives the tool goes down the failed-read branch — leaving the join between the
     * four pieces, each of which is pinned on its own, run by nothing.
     *
     * <p>That join is where the mistakes would be. {@code CoverCounts.tally} takes three
     * interchangeable {@code Set<String>} arguments in a row: swapping {@code described} with the
     * cover ids compiles, inverts the coverless count, and leaves every other test green. The
     * record fixed the shape of the result; the transposition risk moved to the input.
     */
    static String renderListing(List<ScheduledEvent> events, LiveEventDetails details,
                                boolean rawKnown, boolean includeUserCount) {
        Map<String, String> rules = details.rules();
        Map<String, String> covers = details.covers();
        Set<String> described = details.described();
        List<String> returned = details.returned();
        Set<String> recurrenceFailed = details.recurrenceFailed();
        int unidentifiable = details.unidentifiable();

        // The tally is a pure function of the id sets, extracted for the same reason coverCaveat
        // was: it is where the subtle mistakes live — the absent/terminal split, and unlisted as
        // "returned minus those actually listed" — and a transposition here produces confidently
        // wrong text with nothing failing, because every caveat test calls the formatter directly.
        // none() rather than tallying sets that were just cleared: on a failed read there is
        // nothing to count, and coverCaveat says so from rawKnown alone.
        CoverCounts counts = !rawKnown ? CoverCounts.none() : CoverCounts.tally(
                events.stream().map(ScheduledEvent::getId).toList(),
                events.stream().filter(ScheduledEventService::isTerminal)
                        .map(ScheduledEvent::getId).collect(Collectors.toSet()),
                returned, described, covers.keySet(), recurrenceFailed, unidentifiable);
        String caveat = coverCaveat(counts, rawKnown);
        // An empty cache is not an early return. The main path already reports that case: with
        // nothing listed, every event Discord returned lands in `unlisted`, whose clause says the
        // list is incomplete. A branch of its own would mean a second renderer with its own field
        // set, its own failure policy and no accounting for the entries it skipped. One renderer
        // cannot drift from itself.
        //
        // "None" is still a claim, so it is only made when the live read agreed there are none.
        // unidentifiable too: entries that came back with no usable id are not in `returned`, so
        // without this an all-unreadable response reads as "there are none" and drops the very
        // warning that says otherwise.
        if (events.isEmpty() && rawKnown && returned.isEmpty() && unidentifiable == 0) {
            return "No scheduled events found on this server.";
        }
        // Singular when there is one. The caveat below agrees its own has/have and event/events
        // across seven clauses; the line above it should not be the one that does not.
        String header = "Retrieved " + events.size()
                + (events.size() == 1 ? " scheduled event:" : " scheduled events:") + caveat;
        // Every listed event the live read did not describe — returned but unparseable, or not
        // returned at all — minus the terminal ones, which are a different fact: Discord stops
        // returning a finished event on purpose, that is expected rather than a gap, and marking
        // every past event is the line of nothing the cover line exists to avoid.
        //
        // Not just the unreadable ones. Their caveat clause says one event is unaccounted for; it
        // cannot say which, and a row that silently omits its cover line is indistinguishable
        // from one known to have none — which is the question a caller answers when it picks an
        // event to upload to. Rare by construction either way.
        // Empty when the read failed, like the counts three statements up. Without that gate,
        // `described` is empty and every non-terminal event is "undescribed", so a failed read
        // puts the marker on every row of an uncapped listing — directly under a caveat that has
        // just said no cover could be read at all. The marker is worth its line because it is
        // rare; on that branch it is not rare, and it is not news either.
        // A Set over the same ids, because the filter below asks per listed event and `returned`
        // is a List — its order is what the caveat names, not what a membership test wants.
        Set<String> returnedIds = Set.copyOf(returned);
        // Terminal AND missing from the live read is the case the terminal clause covers, and
        // neither marker fires for it. Status alone is the wrong test: CoverCounts counts a
        // finished event that Discord did return but could not parse as `unreadable`, so the
        // caveat says its cover is unknown while its row said nothing.
        Predicate<ScheduledEvent> explainedByTheTerminalClause =
                e -> isTerminal(e) && !returnedIds.contains(e.getId());
        Set<String> coverUnknown = !rawKnown ? Set.of() : events.stream()
                .filter(e -> !described.contains(e.getId()))
                .filter(explainedByTheTerminalClause.negate())
                .map(ScheduledEvent::getId)
                .collect(Collectors.toSet());
        // A different question, and it needs its own answer: `described` is gated on the cover
        // read alone, so an event whose recurrence parsed perfectly well — as "does not recur" —
        // lands outside it whenever its image field did not. Marking that row's schedule unknown
        // contradicts both the read and the header, which says only that its cover is unknown.
        //
        // What this asks instead is whether the recurrence was ever read: it was not if the parse
        // failed, and it was not if Discord never returned the event at all.
        Set<String> scheduleUnknown = !rawKnown ? Set.of() : events.stream()
                .filter(e -> recurrenceFailed.contains(e.getId())
                        || !returnedIds.contains(e.getId()))
                .filter(explainedByTheTerminalClause.negate())
                .map(ScheduledEvent::getId)
                .collect(Collectors.toSet());
        String rows = events.stream()
                .map(e -> renderEvent(e, rules, covers, coverUnknown, scheduleUnknown, includeUserCount))
                .collect(Collectors.joining("\n"));
        // The separator only when there is something to separate. An empty cache whose live read
        // also failed reaches here — it cannot claim "none" — and appending the newline anyway
        // hangs the caveat above a blank line, which reads as a truncated answer.
        return rows.isEmpty() ? header : header + "\n" + rows;
    }

    /**
     * One event's block in the listing.
     *
     * <p>Package-private because this is the last hop of the live read: the counts and the caveat
     * are pinned clause by clause and the parse has its own tests, but both sets build their input
     * by hand, so nothing but this reaches {@code covers.get(id)}. Keying a line off the wrong id
     * prints one event's cover under another's name with every other test still green, and a
     * {@code ScheduledEvent} — unlike {@code RestActionImpl} — is something a test can mock.
     */
    static String renderEvent(ScheduledEvent e, Map<String, String> rules,
                              Map<String, String> covers, Set<String> coverUnknown,
                              Set<String> scheduleUnknown, boolean includeUserCount) {
        StringBuilder sb = new StringBuilder();
        sb.append("- **").append(e.getName()).append("** (ID: ").append(e.getId()).append(")\n");
        sb.append("  • Type: ").append(e.getType()).append(" | Status: ").append(e.getStatus()).append("\n");
        sb.append("  • Start: ").append(e.getStartTime());
        if (e.getEndTime() != null) sb.append(" | End: ").append(e.getEndTime());
        // Same rule as the cover below: omitted when the event does not recur, said outright when
        // nobody could tell. A malformed recurrence and a genuine one-off render identically
        // otherwise, and reading a weekly series as a one-off is the mistake this whole recurrence
        // read exists to prevent.
        String rule = rules.get(e.getId());
        if (rule != null) {
            sb.append("\n  • Recurs: ").append(rule);
        } else if (scheduleUnknown.contains(e.getId())) {
            // One marker for both ways of not knowing — the rule would not parse, or Discord
            // never returned the event at all — because what the row owes the reader is that the
            // schedule is unknown, not which read failed. The caveat above carries the cause.
            //
            // Editing a weekly series as though it were a single event is the mistake this
            // recurrence read exists to prevent, and without a marker such a row is
            // indistinguishable from a genuine one-off.
            sb.append("\n  • Recurs: unknown — the live read did not establish whether this"
                    + " event recurs");
        }
        // Only the URL, and only when there is one. A per-event "none" would be a line of nothing
        // per coverless event on a listing with no result cap; the header count carries that once
        // instead. The recurrence line above omits itself for the same reason.
        //
        // An event the live read did not describe is the exception, and it does get a line.
        // Without one it renders identically to an event known to have no cover, so nine coverless
        // events beside one the read missed produce ten identical rows and the header's counts
        // cannot say which is which — on exactly the question a caller answers when it picks an
        // event to upload a cover to. Rare by construction, so an ordinary listing pays nothing.
        String cover = covers.get(e.getId());
        if (cover != null) {
            sb.append("\n  • Cover image: ").append(cover);
        } else if (coverUnknown.contains(e.getId())) {
            sb.append("\n  • Cover image: unknown — the live read did not describe this event");
        }
        if (includeUserCount) sb.append("\n  • Interested: ").append(e.getInterestedUserCount()).append(" users");
        return sb.toString();
    }

    @Tool(name = "get_guild_scheduled_event_users", description = "Get list of users interested in a scheduled event")
    public String getScheduledEventUsers(
            @ToolParam(description = "Discord server ID", required = false) String guildId,
            @ToolParam(description = "ID of the scheduled event") String eventId,
            @ToolParam(description = "Max number of users to return (default 100)", required = false) String limit,
            @ToolParam(description = "Whether to include full member data with roles (default true)", required = false) String withMember) {

        Guild guild = getGuild(guildId);
        ScheduledEvent event = getEvent(guild, eventId);

        int maxResults = (limit != null && !limit.isEmpty()) ? Integer.parseInt(limit) : 100;
        boolean includeMember = withMember == null || withMember.isEmpty() || Boolean.parseBoolean(withMember);

        List<Member> members = event.retrieveInterestedMembers()
                .stream()
                .limit(maxResults)
                .toList();

        if (members.isEmpty()) {
            return "No interested users found for event: " + event.getName();
        }

        return "Retrieved " + members.size() + " interested users for event **" + event.getName() + "**:\n" +
                members.stream()
                        .map(m -> {
                            StringBuilder sb = new StringBuilder();
                            sb.append("- **").append(m.getUser().getName()).append("** (ID: ").append(m.getId()).append(")");
                            if (includeMember) {
                                String roles = m.getRoles().stream()
                                        .map(r -> r.getName() + " (" + r.getId() + ")")
                                        .collect(Collectors.joining(", "));
                                if (!roles.isEmpty()) sb.append("\n  • Roles: ").append(roles);
                                if (m.getNickname() != null) sb.append("\n  • Nickname: ").append(m.getNickname());
                            }
                            return sb.toString();
                        })
                        .collect(Collectors.joining("\n"));
    }

}
