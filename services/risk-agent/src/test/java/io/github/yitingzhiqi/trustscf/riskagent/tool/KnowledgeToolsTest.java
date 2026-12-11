package io.github.yitingzhiqi.trustscf.riskagent.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp;
import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp.Reply;
import io.github.yitingzhiqi.trustscf.riskagent.downstream.KnowledgeApi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class KnowledgeToolsTest {

    private FakeHttp knowledge;
    private KnowledgeTools tools;

    @BeforeEach
    void setUp() {
        knowledge = new FakeHttp();
        tools = new KnowledgeTools(TestClients.proxy(KnowledgeApi.class, knowledge));
    }

    @AfterEach
    void tearDown() {
        knowledge.close();
    }

    @Test
    void passesTheAnswerWithShortenedCitations() {
        knowledge.then(Reply.ok("""
                {"answered":true,"answer":"超温累计超过 30 分钟的批次不予融资 [1]。","refusalReason":null,
                 "citations":[{"number":1,"chunkId":"c1","docId":"POL-001","version":2,"title":"融资审批制度",
                   "section":"第三条","text":"%s","startOffset":0,"endOffset":300,"contentHash":"ab",
                   "verification":"VERIFIED"}],
                 "warnings":[{"type":"DOCUMENT_NOT_ANCHORED","docId":"POL-002","version":1,"message":"pending"}],
                 "reranked":true,"degraded":[]}
                """.formatted("条".repeat(300))));

        KnowledgeTools.PolicyAnswer a = tools.askPolicy("超温的批次能融资吗？", "policy");

        assertThat(a.answered()).isTrue();
        assertThat(a.citations()).singleElement().satisfies(c -> {
            assertThat(c.title()).isEqualTo("融资审批制度");
            assertThat(c.verification()).isEqualTo("VERIFIED");
            assertThat(c.excerpt()).hasSize(KnowledgeTools.MAX_EXCERPT + 1).endsWith("…");
        });
        assertThat(a.warnings()).singleElement().extracting(KnowledgeTools.Warning::type)
                .isEqualTo("DOCUMENT_NOT_ANCHORED");
        FakeHttp.Recorded request = knowledge.requests().getFirst();
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).isEqualTo("/api/knowledge/answer");
        assertThat(request.body()).contains("\"question\":\"超温的批次能融资吗？\"", "\"docType\":\"POLICY\"");
    }

    @Test
    void aRefusalIsPassedOnNotTurnedIntoAnError() {
        knowledge.then(Reply.ok("""
                {"answered":false,"answer":null,"refusalReason":"NO_EVIDENCE","citations":[],"warnings":[],
                 "reranked":false,"degraded":[]}
                """));

        KnowledgeTools.PolicyAnswer a = tools.askPolicy("公司食堂几点开门？", null);

        assertThat(a.answered()).isFalse();
        assertThat(a.refusalReason()).isEqualTo("NO_EVIDENCE");
        assertThat(knowledge.requests().getFirst().body()).contains("\"docType\":null");
    }

    @Test
    void badInputNeverReachesKnowledge() {
        assertThatThrownBy(() -> tools.askPolicy(" ", null)).hasMessage("question must be 1 to 500 characters");
        assertThatThrownBy(() -> tools.askPolicy("问".repeat(501), null))
                .hasMessage("question must be 1 to 500 characters");
        assertThatThrownBy(() -> tools.askPolicy("问题", "SECRET"))
                .hasMessage("docType must be POLICY, CONTRACT, OTHER or empty");
        assertThat(knowledge.requests()).isEmpty();
    }

    @Test
    void knowledgeUnavailableIsTemporary() {
        knowledge.then(new Reply(503, "{\"code\":\"KNOWLEDGE.SEARCH_UNAVAILABLE\",\"detail\":\"milvus:19530\"}"));
        assertThatThrownBy(() -> tools.askPolicy("问题", null))
                .hasMessage("knowledge is temporarily unavailable; try later");
    }
}
