package io.github.yitingzhiqi.trustscf.llmgateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

class CacheKeysTest {

    @Test
    void sortsRecursivelyAndRemovesWhitespaceWithoutReorderingArrays() throws Exception {
        String canonical = """
                {"items":[{"a":0,"b":1},2,3],"model":"qwen/test"}""";
        String digest = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(("v1\n" + canonical).getBytes(StandardCharsets.UTF_8)));
        String key = key(canonical);
        assertThat(key).isEqualTo("prefix:cache:embeddings:caller:" + digest)
                .isEqualTo(key("""
                        { "model" : "qwen/test", "items" : [ {"b":1, "a":0}, 2, 3 ] }
                        """))
                .isNotEqualTo(key(canonical.replace("2,3", "3,2")))
                .isNotEqualTo(key(canonical.replace("qwen/test", "qwen/tesu")))
                .isNotEqualTo(key(canonical.replace("qwen/test", "openai/test")));
    }

    @Test
    void escapedStringsMatchTheirDecodedValue() {
        assertThat(key("{\"value\":\"a\"}")).isEqualTo(key("{\"value\":\"\\u0061\"}"));
    }

    @Test
    void equivalentNumbersShareTheCanonicalPlainDecimal() {
        assertThat(key("{\"value\":1}")).isEqualTo(key("{\"value\":1.0}")).isEqualTo(key("{\"value\":1e0}"));
        assertThat(key("{\"value\":0}")).isEqualTo(key("{\"value\":0.0}"));
        assertThat(key("{\"value\":1e-8}")).isEqualTo(key("{\"value\":0.00000001}"));
    }

    @Test
    void distinctTypesAndMissingFieldsStayDistinct() {
        assertThat(key("{\"value\":1}")).isNotEqualTo(key("{\"value\":\"1\"}"));
        assertThat(key("{\"value\":true}")).isNotEqualTo(key("{\"value\":\"true\"}"));
        assertThat(key("{\"value\":null}")).isNotEqualTo(key("{}"));
    }

    private static String key(String body) {
        return CacheKeys.key("prefix", "/embeddings", "caller", (ObjectNode) FakeUpstream.JSON.readTree(body));
    }
}
