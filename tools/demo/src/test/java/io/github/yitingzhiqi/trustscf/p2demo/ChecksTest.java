package io.github.yitingzhiqi.trustscf.p2demo;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class ChecksTest {

    private final Story story = Fixtures.story();

    private static JsonNode answer(boolean answered, String text, String citations, String warnings) {
        return Fixtures.json("{\"answered\":" + answered + ",\"answer\":\"" + text + "\",\"refusalReason\":"
                + (answered ? "null" : "\"NO_EVIDENCE\"") + ",\"citations\":[" + citations + "],\"warnings\":["
                + warnings + "]}");
    }

    private static String cite(int n, String docId, int v, String verification) {
        return "{\"number\":" + n + ",\"docId\":\"" + docId + "\",\"version\":" + v + ",\"verification\":\""
                + verification + "\"}";
    }

    @Test
    void acceptsTheExpectedAnswer() {
        JsonNode a = answer(true, "现行单价为 75790 元/吨 [1]。", cite(1, "contract-purchase-0001", 2, "VERIFIED"), "");

        assertThat(Checks.check(a, story.price())).isEmpty();
    }

    @Test
    void reportsWrongFigureMissingSourceAndUnverifiedCitation() {
        JsonNode a = answer(true, "单价为 68900 元/吨 [1]。", cite(1, "contract-purchase-0001", 1, "NOT_ANCHORED"), "");

        assertThat(Checks.check(a, story.price())).containsExactlyInAnyOrder(
                "does not cite contract-purchase-0001:v2 (cites [contract-purchase-0001:v1])",
                "does not state 75790", "citation [1] is NOT_ANCHORED, expected VERIFIED");
    }

    @Test
    void conflictMustCiteBothSides() {
        JsonNode one = answer(true, "合同 15 分钟 [1]，制度 20 分钟。", cite(1, "contract-purchase-0001", 2, "VERIFIED"), "");
        JsonNode both = answer(true, "合同 15 分钟 [1]，制度 20 分钟 [2]。",
                cite(1, "contract-purchase-0001", 2, "VERIFIED") + "," + cite(2, "policy-cold-chain-0001", 1, "VERIFIED"),
                "");

        assertThat(Checks.check(one, story.conflict())).singleElement().asString()
                .startsWith("does not cite policy-cold-chain-0001:v1");
        assertThat(Checks.check(both, story.conflict())).isEmpty();
    }

    @Test
    void refusalAndAnswerAreNotInterchangeable() {
        JsonNode refused = answer(false, "资料中没有相关内容。", "", "");
        JsonNode answered = answer(true, "由某保险公司承保 [1]。", cite(1, "contract-purchase-0001", 2, "VERIFIED"), "");

        assertThat(Checks.check(refused, story.refusal())).isEmpty();
        assertThat(Checks.check(answered, story.refusal())).singleElement().asString().startsWith("expected a refusal");
        assertThat(Checks.check(refused, story.price())).singleElement().asString()
                .isEqualTo("expected an answer, got a refusal (NO_EVIDENCE)");
    }

    @Test
    void tamperedDocumentMustBeFlaggedAndKeptOutOfTheAnswer() {
        String flag = "{\"type\":\"DOCUMENT_TAMPERED\",\"docId\":\"contract-purchase-0001\",\"version\":2}";
        JsonNode good = answer(false, "资料中没有相关内容。", "", flag);
        JsonNode silent = answer(true, "单价 68211 元/吨 [1]。", cite(1, "contract-purchase-0001", 2, "VERIFIED"), "");
        JsonNode otherVersion = answer(false, "x", "",
                "{\"type\":\"DOCUMENT_TAMPERED\",\"docId\":\"contract-purchase-0001\",\"version\":1}");

        assertThat(Checks.checkTampered(good, "contract-purchase-0001", 2, "68211")).isEmpty();
        assertThat(Checks.checkTampered(silent, "contract-purchase-0001", 2, "68211")).containsExactly(
                "no DOCUMENT_TAMPERED warning for contract-purchase-0001:v2",
                "still cites the tampered contract-purchase-0001:v2",
                "the tampered figure 68211 reached the answer");
        assertThat(Checks.checkTampered(otherVersion, "contract-purchase-0001", 2, "68211"))
                .containsExactly("no DOCUMENT_TAMPERED warning for contract-purchase-0001:v2");
    }
}
