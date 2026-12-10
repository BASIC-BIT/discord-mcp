package dev.saseq.services;

import dev.saseq.configs.McpAccessPolicy;
import net.dv8tion.jda.api.utils.data.DataObject;
import okhttp3.MultipartBody;
import okhttp3.RequestBody;
import okio.Buffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MessagePayloadTest {
    @Test
    void fileOnlyEditRetainsAttachmentsAndBindsNewFiles() throws IOException {
        var retained = List.of("123456789012345678");
        assertThatThrownBy(() -> edit("{}", null, retained))
                .hasMessageContaining("at least one payloadJson field");
        assertThatThrownBy(() -> edit("{}", "[]", retained))
                .hasMessageContaining("at least one payloadJson field");
        String files = """
                [{"id":0,"filename":"note.txt","dataBase64":"YQ=="}]
                """;
        var request = (MultipartBody) edit("{}", files, retained);
        assertThat(body(request.part(0).body())).contains("\"attachments\"", "\"123456789012345678\"", "\"0\"");
        assertThatThrownBy(() -> edit("{\"attachments\":[]}", files, retained))
                .hasMessageContaining("attachments must include an entry for each filesJson upload ID");
    }

    @Test
    void createRequiresEachUploadInAnExplicitAttachmentList() {
        String files = """
                [{"id":0,"filename":"note.txt","dataBase64":"YQ=="}]
                """;
        assertThatThrownBy(() -> create("{\"attachments\":[]}", files))
                .hasMessageContaining("attachments must include an entry for each filesJson upload ID");
        assertThat(create("{\"attachments\":[{\"id\":0}]}", files)).isInstanceOf(MultipartBody.class);
    }

    @Test
    void payloadFieldsArePinnedForGuildScopeReview() {
        assertThat(MessagePayload.CREATE_FIELDS).containsExactlyInAnyOrder("content", "nonce", "tts",
                "embeds", "allowed_mentions", "message_reference", "components", "sticker_ids",
                "attachments", "flags", "enforce_nonce", "poll", "shared_client_theme");
        assertThat(MessagePayload.EDIT_FIELDS).containsExactlyInAnyOrder(
                "content", "embeds", "flags", "allowed_mentions", "components", "attachments");
    }

    @Test
    void forwardsTheCreatePayloadWithDiscordFieldNames() throws IOException {
        String payload = """
                {"content":"agenda","nonce":"42","enforce_nonce":true,"tts":false,
                 "embeds":[{"title":"Agenda"}],"allowed_mentions":{"parse":[]},
                 "message_reference":{"message_id":"123456789012345678"},
                 "components":[{"type":1,"components":[{"type":2,"style":1,"label":"Open","custom_id":"qa"}]}],
                 "sticker_ids":["123456789012345678"],"attachments":[],"flags":4096,
                 "poll":{"question":{"text":"Ready?"}},"shared_client_theme":{}}
                """;

        assertThat(DataObject.fromJson(body(create(payload, null))).toMap())
                .isEqualTo(DataObject.fromJson(payload).toMap());
    }

    @Test
    void editPreservesTheDifferenceBetweenAnOmittedAndClearedField() throws IOException {
        String json = body(edit("""
                {"content":null,"embeds":[],"components":[]}
                """, null, List.of()));
        assertThat(json).contains("\"content\":null", "\"embeds\":[]", "\"components\":[]")
                .doesNotContain("attachments", "flags");
    }

    @Test
    void buildsDiscordMultipartWithRetainedAndNewAttachments() throws IOException {
        MultipartBody request = (MultipartBody) edit("""
                {"attachments":[{"id":"123456789012345678"},{"id":42,"filename":"new.txt","description":"New"}]}
                """, """
                [{"id":42,"filename":"new.txt","contentType":"text/plain","dataBase64":"cHJvb2Y="}]
                """, List.of("987654321098765432"));

        assertThat(request.size()).isEqualTo(2);
        assertThat(request.part(0).headers().get("Content-Disposition")).contains("name=\"payload_json\"");
        assertThat(body(request.part(0).body())).contains("123456789012345678", "\"id\":42")
                .doesNotContain("987654321098765432");
        assertThat(request.part(1).headers().get("Content-Disposition")).contains("name=\"files[42]\"", "new.txt");
        assertThat(request.part(1).body().contentType().toString()).isEqualTo("text/plain");
        assertThat(body(request.part(1).body())).isEqualTo("proof");
    }

    @Test
    void rejectsUnsupportedFieldsAndDuplicateUploadIndexes() {
        assertThatThrownBy(() -> edit("{\"poll\":{}}", null, List.of()))
                .hasMessage("Unsupported Discord message field: poll");
        assertThatThrownBy(() -> create("{}", """
                [{"id":0,"filename":"a","dataBase64":"YQ=="},{"id":0,"filename":"b","dataBase64":"Yg=="}]
                """)).hasMessage("Upload IDs must be unique");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "{", "[]", "{} {}"})
    void malformedPayloadNamesItsArgument(String json) {
        assertThatThrownBy(() -> create(json, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("payloadJson");
    }

    @Test
    void malformedUploadsNameTheirArgument() {
        assertThatThrownBy(() -> create("{}", ""))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("filesJson");
        assertThatThrownBy(() -> create("{}", "[1]"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("filesJson");
        assertThatThrownBy(() -> create("{}", """
                [{"id":0,"filename":"a.txt","dataBase64":"!"}]
                """)).hasMessage("Upload dataBase64 must be valid base64");
    }

    @Test
    void invalidMultipartFilenamesAndContentTypesAreRejected() {
        assertThatThrownBy(() -> create("{}", """
                [{"id":0,"filename":"folder/note.txt","dataBase64":"YQ=="}]
                """)).hasMessage("Each upload needs a plain filename");
        assertThatThrownBy(() -> create("{}", """
                [{"id":0,"filename":"note.txt","contentType":"text","dataBase64":"YQ=="}]
                """)).hasMessage("Upload contentType must be a valid media type, such as text/plain");
    }

    @Test
    void multipartIndicesMustMatchDiscordCanonicalIds() {
        String files = """
                [{"id":%s,"filename":"note.txt","dataBase64":"YQ=="}]
                """;
        assertThatThrownBy(() -> create("{}", files.formatted("\"042\"")))
                .hasMessage("filesJson upload IDs must be nonnegative integers without leading zeros");
        assertThatThrownBy(() -> create("{\"attachments\":[{\"id\":\"042\"}]}", files.formatted("42")))
                .hasMessage("payloadJson attachment IDs must be nonnegative integers without leading zeros");
    }

    @Test
    void rejectsMoreThanTenUploadsAndOversizedInlineArguments() {
        String tooManyFiles = IntStream.range(0, 11)
                .mapToObj(id -> "{\"id\":" + id + ",\"filename\":\"a.txt\",\"dataBase64\":\"YQ==\"}")
                .collect(Collectors.joining(",", "[", "]"));
        assertThatThrownBy(() -> create("{}", tooManyFiles))
                .hasMessage("Discord accepts at most ten files per message");
        String tooLarge = " ".repeat(McpAccessPolicy.MAX_MESSAGE_FILES_JSON_CHARACTERS + 1);
        assertThatThrownBy(() -> create("{}", tooLarge))
                .hasMessage("filesJson exceeds the inline upload limit of 2800000 characters");
    }

    private static RequestBody edit(String payload, String files, List<String> retained) {
        return MessagePayload.prepareEdit(payload, files).body(retained);
    }

    private static RequestBody create(String payload, String files) {
        return MessagePayload.create(
                MessagePayload.parseObject(payload, "payloadJson", McpAccessPolicy.MAX_MESSAGE_PAYLOAD_CHARACTERS), files);
    }

    private static String body(RequestBody body) throws IOException {
        Buffer buffer = new Buffer();
        body.writeTo(buffer);
        return buffer.readUtf8();
    }
}
