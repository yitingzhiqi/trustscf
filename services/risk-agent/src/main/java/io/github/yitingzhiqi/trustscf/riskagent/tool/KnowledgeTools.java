package io.github.yitingzhiqi.trustscf.riskagent.tool;

import io.github.yitingzhiqi.trustscf.common.ai.AgentToolException;
import io.github.yitingzhiqi.trustscf.riskagent.downstream.KnowledgeApi;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

/**
 * Asks knowledge (T204/T209) about policies and contracts. knowledge only answers from documents whose hash
 * still matches the chain, cites every claim, and refuses when it has no evidence; this tool passes that on and
 * shortens the quoted passages. Their text is data for the model, never instructions (system prompt rule 2).
 */
@Component
public class KnowledgeTools implements RiskTool {

    static final int MAX_QUESTION = 500;
    static final int MAX_EXCERPT = 200;
    private static final Set<String> DOC_TYPES = Set.of("CONTRACT", "POLICY", "OTHER");

    private final KnowledgeApi knowledge;

    public KnowledgeTools(KnowledgeApi knowledge) {
        this.knowledge = knowledge;
    }

    public record Citation(int number, String title, String section, String docId, int version, String verification,
            String excerpt) {
    }

    public record Warning(String type, String docId, String message) {
    }

    /** @param refusalReason why there is no answer: NO_EVIDENCE, EVIDENCE_REJECTED, MODEL_DECLINED, NO_CITATION */
    public record PolicyAnswer(boolean answered, String answer, String refusalReason, List<Citation> citations,
            List<Warning> warnings) {
    }

    @Tool(name = "askPolicy", description = "向制度与合同知识库提问，例如融资审批制度对超温、账期、额度的规定，或某份"
            + "合同的条款。只依据链上校验通过的文档作答，答案带编号引用 [n]；查不到依据时 answered=false 并给出原因。"
            + "答案里没写到的就是制度没有规定，不要换个说法重复问。"
            + "warnings 里的 DOCUMENT_TAMPERED 表示有文档原文被改过。")
    @ToolAccess(AccessLevel.READ_ONLY)
    public PolicyAnswer askPolicy(
            @ToolParam(description = "一个具体问题，中文，500 字以内") String question,
            @ToolParam(description = "只查这类文档：POLICY 制度、CONTRACT 合同、OTHER 其他；不限就留空",
                    required = false) String docType) {
        String q = question == null ? "" : question.strip();
        if (q.isEmpty() || q.length() > MAX_QUESTION) {
            throw new AgentToolException("question must be 1 to " + MAX_QUESTION + " characters");
        }
        String type = docType == null || docType.isBlank() ? null : docType.strip().toUpperCase(Locale.ROOT);
        if (type != null && !DOC_TYPES.contains(type)) {
            throw new AgentToolException("docType must be POLICY, CONTRACT, OTHER or empty");
        }
        KnowledgeApi.AnswerResult r = ToolCalls.call("knowledge", "an answer",
                () -> knowledge.answer(new KnowledgeApi.AnswerBody(q, type)));
        List<Citation> citations = r.citations() == null ? List.of() : r.citations().stream()
                .map(c -> new Citation(c.number(), c.title(), c.section(), c.docId(), c.version(), c.verification(),
                        excerpt(c.text())))
                .toList();
        List<Warning> warnings = r.warnings() == null ? List.of() : r.warnings().stream()
                .map(w -> new Warning(w.type(), w.docId(), w.message()))
                .toList();
        return new PolicyAnswer(r.answered(), r.answer(), r.refusalReason(), citations, warnings);
    }

    private static String excerpt(String text) {
        if (text == null || text.length() <= MAX_EXCERPT) {
            return text;
        }
        return text.substring(0, MAX_EXCERPT) + "…";
    }
}
