package dev.saseq.services;

import dev.saseq.DiscordSnowflake;
import dev.saseq.configs.McpAccessPolicy;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.RequestBody;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class MessagePayload {
    // The inline JSON cap binds first. Keep Discord's whole-request limit if that cap grows.
    private static final int MAX_REQUEST_BYTES = 25 * 1024 * 1024;
    private static final MediaType JSON = MediaType.get("application/json");
    private static final MediaType OCTET_STREAM = MediaType.get("application/octet-stream");
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder(JsonFactory.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .streamReadConstraints(StreamReadConstraints.builder()
                            .maxStringLength(McpAccessPolicy.MAX_MESSAGE_FILES_JSON_CHARACTERS)
                            .maxNestingDepth(64)
                            .build())
                    .build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();
    static final Set<String> CREATE_FIELDS = Set.of(
            "content", "nonce", "tts", "embeds", "allowed_mentions", "message_reference",
            "components", "sticker_ids", "attachments", "flags", "enforce_nonce", "poll",
            "shared_client_theme");
    static final Set<String> EDIT_FIELDS = Set.of(
            "content", "embeds", "flags", "allowed_mentions", "components", "attachments");

    private MessagePayload() {
    }

    static RequestBody create(Map<String, Object> payload, String filesJson) {
        return build(payload, filesJson, CREATE_FIELDS);
    }

    static RequestBody edit(String payloadJson, String filesJson) {
        Map<String, Object> payload = parseObject(payloadJson, "payloadJson",
                McpAccessPolicy.MAX_MESSAGE_PAYLOAD_CHARACTERS);
        RequestBody body = build(payload, filesJson, EDIT_FIELDS);
        if (payload.isEmpty() && !(body instanceof MultipartBody)) {
            throw new IllegalArgumentException("Provide at least one payloadJson field or file to edit");
        }
        return body;
    }

    private static RequestBody build(Map<String, Object> payload, String filesJson, Set<String> fields) {
        for (String key : payload.keySet()) {
            if (!fields.contains(key)) {
                throw new IllegalArgumentException("Unsupported Discord message field: " + key);
            }
        }
        RequestBody json = RequestBody.create(JSON_MAPPER.writeValueAsString(payload), JSON);
        return withinRequestLimit(filesJson == null ? json : multipart(json, filesJson, payload.get("attachments")));
    }

    static Map<String, Object> parseObject(String value, String argument, int maxCharacters) {
        if (value == null || value.length() > maxCharacters) {
            throw new IllegalArgumentException(argument + " must be a JSON object within "
                    + maxCharacters + " characters");
        }
        return parse(value, argument + " must be a valid JSON object", new TypeReference<>() {});
    }

    private static <T> T parse(String json, String errorMessage, TypeReference<T> type) {
        try {
            T parsed = JSON_MAPPER.readValue(json, type);
            if (parsed != null) {
                return parsed;
            }
        } catch (JacksonException error) {
            throw new IllegalArgumentException(errorMessage, error);
        }
        throw new IllegalArgumentException(errorMessage);
    }

    private static RequestBody multipart(RequestBody json, String filesJson, Object attachments) {
        if (filesJson.length() > McpAccessPolicy.MAX_MESSAGE_FILES_JSON_CHARACTERS) {
            throw new IllegalArgumentException("filesJson exceeds the inline upload limit of "
                    + McpAccessPolicy.MAX_MESSAGE_FILES_JSON_CHARACTERS + " characters");
        }
        List<Map<String, Object>> files = parse(filesJson, "filesJson must be a valid JSON array of uploads",
                new TypeReference<List<Map<String, Object>>>() {});
        if (files.isEmpty()) {
            return json;
        }
        if (files.size() > 10) {
            throw new IllegalArgumentException("Discord accepts at most ten files per message");
        }
        if (attachments instanceof List<?> entries) {
            for (Object entry : entries) {
                if (entry instanceof Map<?, ?> attachment && attachment.containsKey("id")) {
                    requireMultipartId(attachment.get("id"), "payloadJson attachment");
                }
            }
        }
        MultipartBody.Builder body = new MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("payload_json", null, json);
        Set<String> indexes = new HashSet<>();
        for (Map<String, Object> file : files) {
            if (file == null) {
                throw new IllegalArgumentException("Each filesJson entry must be a JSON object");
            }
            String index = requireMultipartId(file.get("id"), "filesJson upload");
            if (!indexes.add(index)) {
                throw new IllegalArgumentException("Upload IDs must be unique");
            }
            if (!(file.get("filename") instanceof String name) || name.isBlank()
                    || name.chars().anyMatch(c -> Character.isISOControl(c) || c == '/' || c == '\\')) {
                throw new IllegalArgumentException("Each upload needs a plain filename");
            }
            if (!(file.get("dataBase64") instanceof String base64)) {
                throw new IllegalArgumentException("Each upload needs a dataBase64 string");
            }
            byte[] bytes;
            try {
                bytes = Base64.getDecoder().decode(base64);
            } catch (IllegalArgumentException error) {
                throw new IllegalArgumentException("Upload dataBase64 must be valid base64", error);
            }
            Object contentType = file.get("contentType");
            if (contentType != null && !(contentType instanceof String)) {
                throw new IllegalArgumentException("Upload contentType must be a string");
            }
            MediaType type = contentType == null ? OCTET_STREAM : MediaType.parse((String) contentType);
            if (type == null) {
                throw new IllegalArgumentException("Upload contentType must be a valid media type, such as text/plain");
            }
            body.addFormDataPart("files[" + index + "]", name, RequestBody.create(bytes, type));
        }
        return body.build();
    }

    private static String requireMultipartId(Object value, String argument) {
        String id = String.valueOf(value);
        if (!DiscordSnowflake.isUnsignedValue(id) || id.length() > 1 && id.startsWith("0")) {
            throw new IllegalArgumentException(argument + " IDs must be nonnegative integers without leading zeros");
        }
        return id;
    }

    private static RequestBody withinRequestLimit(RequestBody body) {
        try {
            if (body.contentLength() > MAX_REQUEST_BYTES) {
                throw new IllegalArgumentException("Message exceeds the 25 MiB Discord request limit");
            }
            return body;
        } catch (IOException error) {
            throw new IllegalStateException("Could not measure the Discord request body", error);
        }
    }
}
