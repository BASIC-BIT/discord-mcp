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
import java.util.ArrayList;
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
        requireSupportedFields(payload, CREATE_FIELDS);
        List<Map<String, Object>> files = parseFiles(filesJson);
        if (!files.isEmpty() && payload.containsKey("attachments")) {
            requireListedUploads(payload.get("attachments"), uploadIds(files));
        }
        return build(payload, files);
    }

    static Edit prepareEdit(String payloadJson, String filesJson) {
        Map<String, Object> payload = parseObject(payloadJson, "payloadJson",
                McpAccessPolicy.MAX_MESSAGE_PAYLOAD_CHARACTERS);
        requireSupportedFields(payload, EDIT_FIELDS);
        List<Map<String, Object>> files = parseFiles(filesJson);
        if (payload.isEmpty() && files.isEmpty()) {
            throw new IllegalArgumentException("Provide at least one payloadJson field or file to edit");
        }
        return new Edit(payload, files);
    }

    record Edit(Map<String, Object> payload, List<Map<String, Object>> files) {
        RequestBody body(List<String> retainedAttachmentIds) {
            if (!files.isEmpty()) {
                prepareEditAttachments(payload, files, retainedAttachmentIds);
            }
            return build(payload, files);
        }
    }

    private static void prepareEditAttachments(Map<String, Object> payload, List<Map<String, Object>> files,
                                               List<String> retainedAttachmentIds) {
        List<String> uploadIds = uploadIds(files);
        if (!payload.containsKey("attachments")) {
            // Discord replaces the attachment list on multipart PATCH unless these IDs are sent back.
            List<Map<String, String>> attachments = new ArrayList<>();
            retainedAttachmentIds.forEach(id -> attachments.add(Map.of("id", id)));
            uploadIds.forEach(id -> attachments.add(Map.of("id", id)));
            payload.put("attachments", attachments);
            return;
        }
        requireListedUploads(payload.get("attachments"), uploadIds);
    }

    private static List<String> uploadIds(List<Map<String, Object>> files) {
        return files.stream().map(file -> requireMultipartId(file.get("id"), "filesJson upload")).toList();
    }

    private static void requireListedUploads(Object value, List<String> uploadIds) {
        if (!(value instanceof List<?> attachments)
                || !attachmentIds(attachments).containsAll(uploadIds)) {
            throw new IllegalArgumentException("payloadJson attachments must include an entry for each filesJson upload ID");
        }
    }

    private static Set<String> attachmentIds(List<?> attachments) {
        Set<String> ids = new HashSet<>();
        for (Object entry : attachments) {
            if (entry instanceof Map<?, ?> attachment && attachment.containsKey("id")) {
                ids.add(requireMultipartId(attachment.get("id"), "payloadJson attachment"));
            }
        }
        return ids;
    }

    private static void requireSupportedFields(Map<String, Object> payload, Set<String> fields) {
        for (String key : payload.keySet()) {
            if (!fields.contains(key)) {
                throw new IllegalArgumentException("Unsupported Discord message field: " + key);
            }
        }
    }

    private static RequestBody build(Map<String, Object> payload, List<Map<String, Object>> files) {
        RequestBody json = RequestBody.create(JSON_MAPPER.writeValueAsString(payload), JSON);
        if (files.isEmpty()) {
            return withinRequestLimit(json);
        }
        return withinRequestLimit(multipart(json, files));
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

    private static List<Map<String, Object>> parseFiles(String filesJson) {
        if (filesJson == null) {
            return List.of();
        }
        if (filesJson.length() > McpAccessPolicy.MAX_MESSAGE_FILES_JSON_CHARACTERS) {
            throw new IllegalArgumentException("filesJson exceeds the inline upload limit of "
                    + McpAccessPolicy.MAX_MESSAGE_FILES_JSON_CHARACTERS + " characters");
        }
        List<Map<String, Object>> files = parse(filesJson, "filesJson must be a valid JSON array of uploads",
                new TypeReference<List<Map<String, Object>>>() {});
        if (files.size() > 10) {
            throw new IllegalArgumentException("Discord accepts at most ten files per message");
        }
        if (files.contains(null)) {
            throw new IllegalArgumentException("Each filesJson entry must be a JSON object");
        }
        return files;
    }

    private static MultipartBody multipart(RequestBody json, List<Map<String, Object>> files) {
        MultipartBody.Builder body = new MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("payload_json", null, json);
        Set<String> indexes = new HashSet<>();
        for (Map<String, Object> file : files) {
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
