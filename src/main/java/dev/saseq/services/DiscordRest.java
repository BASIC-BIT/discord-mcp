package dev.saseq.services;

import dev.saseq.DiscordSnowflake;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.requests.Method;
import net.dv8tion.jda.api.requests.Route;
import net.dv8tion.jda.api.utils.data.DataObject;
import net.dv8tion.jda.internal.requests.RestActionImpl;

import java.util.Arrays;

final class DiscordRest {
    private static final int MAX_RESPONSE_CHARACTERS = 256_000;

    private DiscordRest() {}

    static int pageSize(Integer limit) {
        int size = limit == null ? 25 : limit;
        if (size < 1 || size > 100) {
            throw new IllegalArgumentException("limit must be between 1 and 100");
        }
        return size;
    }

    static String resolveGuildId(String guildId, String defaultGuildId) {
        String target = guildId == null || guildId.isBlank() ? defaultGuildId : guildId;
        if (!DiscordSnowflake.isValid(target)) {
            throw new IllegalArgumentException("Provide guildId as a Discord snowflake or configure DISCORD_GUILD_ID");
        }
        return DiscordSnowflake.canonicalize(target);
    }

    static Route.CompiledRoute route(Method method, String path, String... ids) {
        String[] validated = Arrays.stream(ids).map(DiscordSnowflake::canonicalize).toArray(String[]::new);
        return Route.custom(method, path).compile(validated);
    }

    static String request(JDA jda, Route.CompiledRoute route, DataObject body) {
        String result = execute(jda, route, body);
        if (result.length() <= MAX_RESPONSE_CHARACTERS) {
            return result;
        }
        if (route.getMethod() != Method.GET) {
            throw new IllegalStateException("Discord response exceeded the 256,000-character limit."
                    + " Verify the resulting state before retrying the write.");
        }
        String path = route.getCompiledRoute();
        if (path.contains("?limit=") || path.contains("&limit=")) {
            throw new IllegalStateException("Discord response exceeded the 256,000-character limit. Request fewer results.");
        }
        return DataObject.empty().put("truncated", true).put("responseCharacters", result.length())
                .put("jsonPrefix", result.substring(0, result.offsetByCodePoints(0, 16_000))).toString();
    }

    static DataObject readCompleteObject(JDA jda, Route.CompiledRoute route, int maxCharacters) {
        String result = execute(jda, route, null);
        if (result.length() > maxCharacters) {
            throw new IllegalStateException("Discord returned too much configuration data to preserve during the update");
        }
        return DataObject.fromJson(result);
    }

    private static String execute(JDA jda, Route.CompiledRoute route, DataObject body) {
        String result = new RestActionImpl<String>(jda, route, body,
                (response, request) -> response.code == 204 ? "" : response.getString()).complete();
        if (result == null) {
            throw new IllegalStateException("Discord response unavailable");
        }
        return result;
    }
}
