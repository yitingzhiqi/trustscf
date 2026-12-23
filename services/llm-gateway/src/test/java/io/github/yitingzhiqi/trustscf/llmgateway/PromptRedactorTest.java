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
    // Synthetic fixture: unused region code, GB 32100 check character.
    static final String CREDIT_CODE = "91990000MA00TEXT06";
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

    @ParameterizedTest
    @CsvSource({
        // Accepted spellings.
        "91990000MA00TEXT06,[CREDIT_CODE_1]",
        "91990000ma00text06,[CREDIT_CODE_1]",
        "'信用代码：91990000MA00TEXT06，','信用代码：[CREDIT_CODE_1]，'",
        "919900000000000018,[CREDIT_CODE_1]",
        "990000 20000229 001X,[ID_CARD_1]",
        "990000-20000229-001X,[ID_CARD_1]",
        "4000 0000 0000 0002,[BANK_CARD_1]",
        "4000-0000-0000-0002,[BANK_CARD_1]",
        "4000 0000 0000 0000 006,[BANK_CARD_1]",
        "4000 0000 0000 0002 3 cards,[BANK_CARD_1] 3 cards",
        "1234 4000 0000 0000 0002,1234 [BANK_CARD_1]",
        "139 0000 0001,[PHONE_1]",
        "+86 139-0000-0001,[PHONE_1]",
        "0086 13900000001,[PHONE_1]",
        // Look-alikes that must stay.
        "91990000MA00TEXT07,91990000MA00TEXT07",
        "91990000MA00TEXI06,91990000MA00TEXI06",
        "81990000MA00TEXT06,81990000MA00TEXT06",
        "X91990000MA00TEXT06,X91990000MA00TEXT06",
        "91990000MA00TEXT0,91990000MA00TEXT0",
        "990000 20000229 0010,990000 20000229 0010",
        "990000-20000229 001X,990000-20000229 001X",
        "4000 0000 0000 0003,4000 0000 0000 0003",
        "4000-0000 0000-0002,4000-0000 0000-0002",
        "2026 2027 2028 2029,2026 2027 2028 2029",
        "score 0.8234567890123457,score 0.8234567890123457",
        "139 00000 001,139 00000 001",
        "2026-12-22 08:00:00,2026-12-22 08:00:00",
        "ORD-20261222-000123,ORD-20261222-000123",
        "40000000-0000-4000-8000-000000000002,40000000-0000-4000-8000-000000000002"
    })
    void separatesIdentifiersFromLookAlikes(String input, String expected) {
        assertThat(redactContent(input)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource(quoteCharacter = '`', value = {
        "{\"note\":\"a\\n13900000001\\tb\"}|{\"note\":\"a\\n[PHONE_1]\\tb\"}",
        "{\"note\":\"a\\nfixture@example.test\"}|{\"note\":\"a\\n[EMAIL_1]\"}",
        "{\"note\":\"\\u7535\\u8bdd13900000001\"}|{\"note\":\"\\u7535\\u8bdd[PHONE_1]\"}",
        "{\"note\":\"\\u7535\\u8bddfixture@example.test\"}|{\"note\":\"\\u7535\\u8bdd[EMAIL_1]\"}"
    }, delimiter = '|')
    void findsIdentifiersAfterJsonEscapesInSerializedText(String input, String expected) {
        assertThat(redactContent(input)).isEqualTo(expected);
        assertThat(redactArguments(input)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource(quoteCharacter = '`', value = {
        "{\"phone\":13900000001}|{\"phone\":\"[PHONE_1]\"}",
        "{\"q\":\"a \\\" b\",\"cards\":[4000000000000002, 7]}|{\"q\":\"a \\\" b\",\"cards\":[\"[BANK_CARD_1]\", 7]}",
        "{\"amount\":13900000001.50,\"delta\":-13900000001}|{\"amount\":13900000001.50,\"delta\":-13900000001}",
        "{\"amount\":13900000001.50,\"phone\":\"13900000001\"}|{\"amount\":13900000001.50,\"phone\":\"[PHONE_1]\"}",
        "13900000001|\"[PHONE_1]\"",
        "{\"phone\":13900000001|{\"phone\":[PHONE_1]"
    }, delimiter = '|')
    void keepsToolArgumentsValidJson(String input, String expected) {
        assertThat(redactArguments(input)).isEqualTo(expected);
    }

    @Test
    void coversTheRemainingFreeTextFieldsButNotNames() {
        var body = (ObjectNode) FakeUpstream.JSON.readTree("""
                {"user":"%1$s","metadata":{"note":"%1$s"},
                 "messages":[{"role":"assistant","name":"%1$s","reasoning_content":"%1$s","refusal":"%1$s",
                   "content":[{"type":"refusal","refusal":"%1$s"}],
                   "function_call":{"name":"%1$s","arguments":"{\\"phone\\":%1$s}"}}],
                 "tools":[{"type":"function","function":{"name":"%1$s","description":"call %1$s",
                   "parameters":{"properties":{"name":{"description":"%1$s","enum":["%1$s","other",5]}}}}}],
                 "response_format":{"json_schema":{"name":"%1$s","schema":{"const":"%1$s"}}}}
                """.formatted(PHONE));
        var expected = (ObjectNode) FakeUpstream.JSON.readTree("""
                {"user":"[PHONE_1]","metadata":{"note":"%1$s"},
                 "messages":[{"role":"assistant","name":"%1$s","reasoning_content":"[PHONE_1]","refusal":"[PHONE_1]",
                   "content":[{"type":"refusal","refusal":"[PHONE_1]"}],
                   "function_call":{"name":"%1$s","arguments":"{\\"phone\\":\\"[PHONE_1]\\"}"}}],
                 "tools":[{"type":"function","function":{"name":"%1$s","description":"call [PHONE_1]",
                   "parameters":{"properties":{"name":{"description":"[PHONE_1]","enum":["[PHONE_1]","other",5]}}}}}],
                 "response_format":{"json_schema":{"name":"%1$s","schema":{"const":"[PHONE_1]"}}}}
                """.formatted(PHONE));
        assertThat(redactor.redact(ChatRoutes.CHAT, body).body()).isEqualTo(expected);
    }

    private String redactContent(String text) {
        ObjectNode body = FakeUpstream.JSON.createObjectNode();
        body.putArray("messages").addObject().put("content", text);
        return redactor.redact(ChatRoutes.CHAT, body).body().at("/messages/0/content").stringValue();
    }

    private String redactArguments(String text) {
        ObjectNode body = FakeUpstream.JSON.createObjectNode();
        body.putArray("messages").addObject().putArray("tool_calls").addObject().putObject("function")
                .put("arguments", text);
        return redactor.redact(ChatRoutes.CHAT, body).body()
                .at("/messages/0/tool_calls/0/function/arguments").stringValue();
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

    @ParameterizedTest
    @CsvSource({
        "4000 0000 0000 0002 / 4000000000000002 / 4000-0000-0000-0002,"
                + "[BANK_CARD_1] / [BANK_CARD_1_SAME_VALUE_OTHER_FORMAT_2] / [BANK_CARD_1_SAME_VALUE_OTHER_FORMAT_3]",
        "13900000001 +86 139-0000-0001 13900000002,[PHONE_1] [PHONE_1_SAME_VALUE_OTHER_FORMAT_2] [PHONE_2]",
        "99000020000229001X 990000 20000229 001x,[ID_CARD_1] [ID_CARD_1_SAME_VALUE_OTHER_FORMAT_2]",
        "91990000MA00TEXT06 91990000ma00text06,[CREDIT_CODE_1] [CREDIT_CODE_1_SAME_VALUE_OTHER_FORMAT_2]",
        "fixture@example.test Fixture@Example.test,[EMAIL_1] [EMAIL_1_SAME_VALUE_OTHER_FORMAT_2]",
        "13900000001 139 0000 0001 [PHONE_1_SAME_VALUE_OTHER_FORMAT_2],[PHONE_1] [PHONE_1_SAME_VALUE_OTHER_FORMAT_3] [PHONE_1_SAME_VALUE_OTHER_FORMAT_2]"
    })
    void marksOtherSpellingsOfTheSameIdentifier(String input, String expected) {
        assertThat(redactContent(input)).isEqualTo(expected);
    }

    @Test
    void restoresEverySpellingAsWritten() {
        ObjectNode body = FakeUpstream.JSON.createObjectNode();
        body.putArray("messages").addObject().put("content", PHONE + " 139 0000 0001");
        byte[] restored = redactor.redact(ChatRoutes.CHAT, body).restore(FakeUpstream.JSON.writeValueAsBytes(
                FakeUpstream.JSON.readTree("""
                        {"choices":[{"message":{"content":"[PHONE_1_SAME_VALUE_OTHER_FORMAT_2]=[PHONE_1] [PHONE_1_SAME_VALUE_OTHER_FORMAT_3]"}}]}
                        """)));
        assertThat(FakeUpstream.JSON.readTree(restored).at("/choices/0/message/content").stringValue())
                .isEqualTo("139 0000 0001=" + PHONE + " [PHONE_1_SAME_VALUE_OTHER_FORMAT_3]");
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
