package io.github.yitingzhiqi.trustscf.common.core.logging;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SensitiveDataMaskerTest {

    @ParameterizedTest
    @ValueSource(strings = {"password", "PASSWORD", "db.password", "api_key", "apiKey", "Authorization",
            "secret-key", "accessToken", "idCard", "mobile"})
    void recognisesSensitiveKeys(String key) {
        assertThat(SensitiveDataMasker.isSensitiveKey(key)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"requestId", "message", "orderNo", "amount", "tokenizer.name", ""})
    void leavesOrdinaryKeysAlone(String key) {
        assertThat(SensitiveDataMasker.isSensitiveKey(key)).isFalse();
    }

    @Test
    void nullKeyIsNotSensitive() {
        assertThat(SensitiveDataMasker.isSensitiveKey(null)).isFalse();
    }

    @Test
    void masksKeyValuePairsInFreeText() {
        var masked = SensitiveDataMasker.maskText("connect user=app password=s3cr3t! api_key: \"abc def\" token=xyz;");

        assertThat(masked)
                .contains("user=app")
                .contains("password=******")
                .contains("api_key: ******")
                .contains("token=******")
                .doesNotContain("s3cr3t", "abc def", "xyz");
    }

    @Test
    void masksQuotedKeysInJsonText() {
        var masked = SensitiveDataMasker.maskText("body {\"sku\":\"A\",\"password\":\"synthetic-secret\",\"apiKey\": \"k-1\"}");

        assertThat(masked).contains("\"sku\":\"A\"").doesNotContain("synthetic-secret", "k-1");
    }

    @Test
    void masksEscapedJsonAndSingleQuotes() {
        var masked = SensitiveDataMasker.maskText("raw {\\\"token\\\":\\\"t-123\\\"} and {'secret': 'abc'}");

        assertThat(masked).doesNotContain("t-123", "abc");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"password\":\"start\\\"synthetic-secret\"}",
        "{\"password\":\"back\\\\slash-synthetic-secret\"}",
        "raw {\\\"token\\\":\\\"a\\\\\\\"synthetic-secret\\\"}",
        "{'secret': 'it\\'s synthetic-secret'}",
        "token=\"unterminated synthetic-secret"})
    void escapedCharactersInsideQuotedValuesDoNotLeakTheRest(String text) {
        assertThat(SensitiveDataMasker.maskText(text)).doesNotContain("synthetic-secret");
    }

    @Test
    void masksBearerTokens() {
        assertThat(SensitiveDataMasker.maskText("Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig"))
                .isEqualTo("Authorization: ******");
        assertThat(SensitiveDataMasker.maskText("a=1\nAuthorization: Basic YTpi\nb=2")).isEqualTo("a=1\nAuthorization: ******\nb=2");
        assertThat(SensitiveDataMasker.maskText("sent bearer eyJhbGciOiJIUzI1NiJ9.payload.sig")).isEqualTo("sent bearer ******");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Authorization: Basic YTpi", "auth bearer abc", "authorization=Bearer x1",
        "{\"Authorization\":\"Basic YTpi\"}", "Proxy-Authorization: Digest YTpi",
        "Authorization: Digest username=\"YTpi\", realm=\"test\", response=\"abc\"",
        "header digest response=\"YTpi\""})
    void masksShortAuthenticationCredentials(String text) {
        assertThat(SensitiveDataMasker.maskText(text)).doesNotContain("YTpi", "abc", "x1");
    }

    @Test
    void masksMobileNumbersAndResidentIds() {
        var masked = SensitiveDataMasker.maskText("buyer 13812345678 id 11010519491231002X ok");

        assertThat(masked).isEqualTo("buyer 138****5678 id 110***********002X ok");
    }

    @Test
    void doesNotTouchLongerNumbersOrHashes() {
        var text = "order 202612091234567890123 hash 0x13812345678abcdef amount 1234567.89";

        assertThat(SensitiveDataMasker.maskText(text)).isEqualTo(text);
    }

    @Test
    void nullAndEmptyPassThrough() {
        assertThat(SensitiveDataMasker.maskText(null)).isNull();
        assertThat(SensitiveDataMasker.maskText("")).isEmpty();
    }

    @Test
    void valueProcessorHidesSensitiveMembersCompletelyAndScansTheRest() {
        var processor = new MaskingJsonMembersCustomizer.MaskingValueProcessor();

        assertThat(processor.processValue(null, "call with password=p")).isEqualTo("call with password=******");
        assertThat(processor.processValue(null, null)).isNull();
    }
}
