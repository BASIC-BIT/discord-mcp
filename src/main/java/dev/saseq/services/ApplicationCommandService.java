package dev.saseq.services;

import dev.saseq.DiscordSnowflake;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.requests.Method;
import net.dv8tion.jda.api.utils.data.DataObject;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Set;
import java.util.stream.Stream;

@Service
public class ApplicationCommandService {
    private static final String APPLICATION = "applications/{application_id}";
    private static final String GLOBAL_COMMANDS = APPLICATION + "/commands";
    private static final String GLOBAL_COMMAND = GLOBAL_COMMANDS + "/{command_id}";
    private static final String GUILD_COMMANDS = APPLICATION + "/guilds/{guild_id}/commands";
    private static final String GUILD_COMMAND = GUILD_COMMANDS + "/{command_id}";
    private static final Set<String> COMMAND_FIELDS = Set.of("name", "name_localizations", "description",
            "description_localizations", "options", "default_member_permissions", "nsfw",
            "integration_types", "contexts", "type", "handler");

    private final JDA jda;
    private final String defaultGuildId;

    public ApplicationCommandService(JDA jda, @Value("${DISCORD_GUILD_ID:}") String defaultGuildId) {
        this.jda = jda;
        this.defaultGuildId = defaultGuildId;
    }

    @Tool(name = "list_guild_application_commands", description = "List this bot application's commands registered in a server")
    public String listGuildApplicationCommands(
            @ToolParam(description = "Discord server ID", required = false) String guildId) {
        return request(Method.GET, GUILD_COMMANDS, null, getGuildId(guildId));
    }

    @Tool(name = "get_guild_application_command", description = "Read one command registered in a server by this bot's application")
    public String getGuildApplicationCommand(
            @ToolParam(description = "Discord server ID", required = false) String guildId,
            @ToolParam(description = "Application command ID") String commandId) {
        return request(Method.GET, GUILD_COMMAND, null, getGuildId(guildId), commandId);
    }

    @Tool(name = "create_guild_application_command", description = "Create a server command for this bot's application. Discord replaces a command with the same name and type.")
    public String createGuildApplicationCommand(
            @ToolParam(description = "Discord server ID", required = false) String guildId,
            @ToolParam(description = "Discord command JSON. Include name, type, description, or options as appropriate.") String commandJson) {
        return request(Method.POST, GUILD_COMMANDS, commandBody(commandJson), getGuildId(guildId));
    }

    @Tool(name = "edit_guild_application_command", description = "Edit one server command registered by this bot's application")
    public String editGuildApplicationCommand(
            @ToolParam(description = "Discord server ID", required = false) String guildId,
            @ToolParam(description = "Application command ID") String commandId,
            @ToolParam(description = "Discord command JSON. Include name, type, description, or options as appropriate.") String commandJson) {
        return request(Method.PATCH, GUILD_COMMAND, commandBody(commandJson), getGuildId(guildId), commandId);
    }

    @Tool(name = "delete_guild_application_command", description = "Delete one server command registered by this bot's application")
    public String deleteGuildApplicationCommand(
            @ToolParam(description = "Discord server ID", required = false) String guildId,
            @ToolParam(description = "Application command ID") String commandId) {
        request(Method.DELETE, GUILD_COMMAND, null, getGuildId(guildId), commandId);
        return "Deleted server command " + commandId;
    }

    @Tool(name = "list_global_application_commands", description = "List this bot application's global commands")
    public String listGlobalApplicationCommands() {
        return request(Method.GET, GLOBAL_COMMANDS, null);
    }

    @Tool(name = "get_global_application_command", description = "Read one of this bot application's global commands")
    public String getGlobalApplicationCommand(
            @ToolParam(description = "Application command ID") String commandId) {
        return request(Method.GET, GLOBAL_COMMAND, null, commandId);
    }

    @Tool(name = "create_global_application_command", description = "Create a global command for this bot's application. Discord replaces a command with the same name and type.")
    public String createGlobalApplicationCommand(
            @ToolParam(description = "Discord command JSON. Include name, type, description, or options as appropriate.") String commandJson) {
        return request(Method.POST, GLOBAL_COMMANDS, commandBody(commandJson));
    }

    @Tool(name = "edit_global_application_command", description = "Edit one of this bot application's global commands")
    public String editGlobalApplicationCommand(
            @ToolParam(description = "Application command ID") String commandId,
            @ToolParam(description = "Discord command JSON. Include name, type, description, or options as appropriate.") String commandJson) {
        return request(Method.PATCH, GLOBAL_COMMAND, commandBody(commandJson), commandId);
    }

    @Tool(name = "delete_global_application_command", description = "Delete one of this bot application's global commands")
    public String deleteGlobalApplicationCommand(
            @ToolParam(description = "Application command ID") String commandId) {
        request(Method.DELETE, GLOBAL_COMMAND, null, commandId);
        return "Deleted global command " + commandId;
    }

    private String getGuildId(String guildId) {
        return DiscordSnowflake.canonicalize(guildId == null || guildId.isBlank() ? defaultGuildId : guildId);
    }

    private String request(Method method, String path, DataObject body, String... ids) {
        String[] routeIds = Stream.concat(Stream.of(jda.getSelfUser().getApplicationId()), Stream.of(ids))
                .toArray(String[]::new);
        return DiscordRest.request(jda, DiscordRest.route(method, path, routeIds), body);
    }

    private static DataObject commandBody(String json) {
        if (json == null || json.length() > 16_384) {
            throw new IllegalArgumentException("Provide a command JSON object of at most 16,384 characters");
        }
        DataObject body = DataObject.fromJson(json);
        if (body.keys().isEmpty() || !COMMAND_FIELDS.containsAll(body.keys())) {
            throw new IllegalArgumentException("Supply one or more supported command fields: " + COMMAND_FIELDS);
        }
        return body;
    }
}
