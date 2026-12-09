package io.github.yitingzhiqi.trustscf.common.core.logging;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.json.JsonWriter;

class MaskingJsonMembersCustomizerTest {

    record Event(String message, Map<String, String> mdc) {
    }

    @Test
    void masksMessagesAndHidesSensitiveMembers() {
        JsonWriter<Event> writer = JsonWriter.of(members -> {
            new MaskingJsonMembersCustomizer().customize(cast(members));
            members.add("message", Event::message);
            members.addMapEntries(Event::mdc);
        });

        var json = writer.writeToString(new Event("login password=synthetic-secret",
                Map.of("requestId", "r-1", "authorization", "Basic abc")));

        assertThat(json).contains("\"message\":\"login password=******\"")
                .contains("\"requestId\":\"r-1\"")
                .contains("\"authorization\":\"******\"")
                .doesNotContain("synthetic-secret", "abc");
    }

    @SuppressWarnings("unchecked")
    private static JsonWriter.Members<Object> cast(JsonWriter.Members<?> members) {
        return (JsonWriter.Members<Object>) members;
    }
}
