package dev.saseq.services;

import dev.saseq.DiscordSnowflake;
import net.dv8tion.jda.api.utils.data.DataArray;
import net.dv8tion.jda.api.utils.data.DataObject;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.RequestBody;

import java.io.IOException;
import java.util.Base64;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

final class MessagePayload {
    private static final int MAX_REQUEST_BYTES = 25 * 1024 * 1024;
    private static final int MAX_FILES_JSON_CHARACTERS = 35_100_000;
    private static final MediaType JSON = MediaType.get("application/json");
    private static final MediaType OCTET_STREAM = MediaType.get("application/octet-stream");
    private static final Set<String> CREATE_FIELDS = Set.of(
            "content", "nonce", "tts", "embeds", "allowed_mentions", "message_reference",
            "components", "sticker_ids", "attachments", "flags", "enforce_nonce", "poll",
            "shared_client_theme");
    private static final Set<String> EDIT_FIELDS = Set.of(
            "content", "embeds", "flags", "allowed_mentions", "components", "attachments");

    private MessagePayload() {
    }

    static RequestBody create(String payloadJson, String filesJson) {
        return build(payloadJson, filesJson, CREATE_FIELDS);
    }

    static RequestBody edit(String payloadJson, String filesJson) {
        return build(payloadJson, filesJson, EDIT_FIELDS);
    }

    private static RequestBody build(String payloadJson, String filesJson, Set<String> fields) {
        if (payloadJson == null || payloadJson.length() > MAX_REQUEST_BYTES) {
            throw new IllegalArgumentException("Provide a Discord message JSON object within 25 MiB");
        }
        DataObject payload = DataObject.fromJson(payloadJson);
        for (String key : payload.keys()) {
            if (!fields.contains(key)) {
                throw new IllegalArgumentException("Unsupported Discord message field: " + key);
            }
        }
        RequestBody json = RequestBody.create(payload.toString(), JSON);
        return withinRequestLimit(filesJson == null ? json : multipart(json, filesJson));
    }

    private static RequestBody multipart(RequestBody json, String filesJson) {
        if (filesJson.length() > MAX_FILES_JSON_CHARACTERS) {
            throw new IllegalArgumentException("Encoded uploads exceed the Discord request limit");
        }
        DataArray files = DataArray.fromJson(filesJson);
        if (files.length() == 0) {
            return json;
        }
        if (files.length() > 10) {
            throw new IllegalArgumentException("Discord accepts at most ten files per message");
        }
        MultipartBody.Builder body = new MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("payload_json", null, json);
        Set<String> indexes = new HashSet<>();
        long totalFileBytes = 0;
        for (int i = 0; i < files.length(); i++) {
            Map<String, Object> file = files.getObject(i).toMap();
            String id = String.valueOf(file.get("id"));
            if (!DiscordSnowflake.isUnsignedValue(id)) {
                throw new IllegalArgumentException("Upload IDs must be nonnegative integers");
            }
            String index = Long.toUnsignedString(Long.parseUnsignedLong(id));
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
            byte[] bytes = Base64.getDecoder().decode(base64);
            totalFileBytes += bytes.length;
            if (totalFileBytes > MAX_REQUEST_BYTES) {
                throw new IllegalArgumentException("Uploads exceed the 25 MiB Discord request limit");
            }
            Object contentType = file.get("contentType");
            if (contentType != null && !(contentType instanceof String)) {
                throw new IllegalArgumentException("Upload contentType must be a string");
            }
            MediaType type = contentType == null ? OCTET_STREAM : MediaType.get((String) contentType);
            body.addFormDataPart("files[" + index + "]", name, RequestBody.create(bytes, type));
        }
        return body.build();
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
