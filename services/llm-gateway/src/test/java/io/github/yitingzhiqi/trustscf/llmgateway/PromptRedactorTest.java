package io.github.yitingzhiqi.trustscf.llmgateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.node.ObjectNode;

class PromptRedactorTest {

    // Synthetic fixture: unused region code, leap-day birth date, GB 11643 check digit.
    static final String ID_CARD = "99000020000229001X";
    // Synthetic fixture: constructed with a Luhn check digit.
    static final String BANK_CARD = "9900000000000010";
    static final String PHONE = "13900000001";
    static final String OTHER_PHONE = "13900000002";
    static final String EMAIL = "fixture@example.test";

    private final PromptRedactor redactor = new PromptRedactor(FakeUpstream.JSON, true, PromptRedactor.DEFAULT_TYPES);

    @ParameterizedTest
    @CsvSource({
        "990000200002290010,990000200002290010",
        "990000200102290017,990000200102290017",
        "9900000000000011,9900000000000011",
        "013900000001,013900000001",
        "ab13900000001cd,ab13900000001cd",
        "990000200022901,990000200022901",
        "+86 13900000001,[PHONE_1]",
        "8613900000001,[PHONE_1]",
        "86-13900000001,[PHONE_1]",
        "99000020000229001x,[ID_CARD_1]",
        "9900000000000000010,[BANK_CARD_1]",
        "138012200002290039,[ID_CARD_1]",
        "'客户：13900000001。','客户：[PHONE_1]。'"
    })
    void validatesCandidatesAndBoundaries(String input, String expected) {
        ObjectNode body = FakeUpstream.JSON.createObjectNode();
        body.putArray("messages").addObject().put("content", input);
        var result = redactor.redact(ChatRoutes.CHAT, body);
        assertThat(result.body().at("/messages/0/content").stringValue()).isEqualTo(expected);
        assertThat(body.at("/messages/0/content").stringValue()).isEqualTo(input);
    }

    @Test
    void assignsInReadingOrderAndReusesValuesAcrossMessages() {
        var body = (ObjectNode) FakeUpstream.JSON.readTree("""
                {"messages":[{"role":"system","content":"%s"},
                             {"role":"user","content":"%s %s"},
                             {"role":"tool","content":"%s"}]}
                """.formatted(PHONE, OTHER_PHONE, PHONE, PHONE));
        var first = redactor.redact(ChatRoutes.CHAT, body);
        var second = redactor.redact(ChatRoutes.CHAT, body.deepCopy());
        assertThat(first.body()).isEqualTo(second.body());
        assertThat(first.counts()).isEqualTo(second.counts()).isEqualTo(Map.of("PHONE", 2));
        assertThat(first.body().at("/messages/0/content").stringValue()).isEqualTo("[PHONE_1]");
        assertThat(first.body().at("/messages/1/content").stringValue()).isEqualTo("[PHONE_2] [PHONE_1]");
        assertThat(first.body().at("/messages/2/content").stringValue()).isEqualTo("[PHONE_1]");
    }

    @Test
    void reservesLiteralsThroughoutTheRequestAndRestoresOnlyIssuedTokens() {
        var body = (ObjectNode) FakeUpstream.JSON.readTree("""
                {"messages":[{"content":"%s [PHONE_1]"}],"tools":[{"description":"[PHONE_2]"}]}
                """.formatted(PHONE));
        var result = redactor.redact(ChatRoutes.CHAT, body);
        assertThat(result.body().at("/messages/0/content").stringValue()).isEqualTo("[PHONE_3] [PHONE_1]");
        byte[] restored = result.restore(FakeUpstream.JSON.writeValueAsBytes(FakeUpstream.JSON.readTree("""
                {"choices":[{"message":{"content":"[PHONE_1] [PHONE_2] [PHONE_3] [PHONE 3] [PHONE_4]"}}]}
                """)));
        assertThat(FakeUpstream.JSON.readTree(restored).at("/choices/0/message/content").stringValue())
                .isEqualTo("[PHONE_1] [PHONE_2] " + PHONE + " [PHONE 3] [PHONE_4]");
    }
}
