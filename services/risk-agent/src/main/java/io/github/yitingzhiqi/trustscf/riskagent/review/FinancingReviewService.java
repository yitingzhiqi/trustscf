package io.github.yitingzhiqi.trustscf.riskagent.review;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import io.github.yitingzhiqi.trustscf.riskagent.RiskAgentErrorCode;
import io.github.yitingzhiqi.trustscf.riskagent.review.Proposal.Decision;
import io.github.yitingzhiqi.trustscf.riskagent.review.Proposal.Status;
import io.github.yitingzhiqi.trustscf.riskagent.run.AgentRunService;
import io.github.yitingzhiqi.trustscf.riskagent.scf.ScfCoreApi;
import io.github.yitingzhiqi.trustscf.riskagent.scf.ScfCoreApi.FinancingView;
import java.time.Clock;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Advice first, action only by a person (T303, ADR-0008):
 *
 * <ol>
 *   <li>{@link #review}: a funder asks about one financing in status REQUESTED. risk-agent reads it (as
 *       {@code RISK_AGENT}), lets the agent investigate with its read-only tools, checks the answer
 *       ({@link AdviceParser}) and stores it as a PENDING proposal bound to the financing as it was read.</li>
 *   <li>{@link #decide}: a funder approves or rejects. The proposal must still be PENDING and unexpired, the
 *       financing unchanged since the review; overriding the advice needs a reason. Only then is the decision
 *       carried out on scf-core's own endpoint, as that funder.</li>
 * </ol>
 *
 * The model never gets a write tool: nothing it says can reach {@link ScfDecisionClient}.
 */
@Service
public class FinancingReviewService {

    static final String REVIEWABLE_STATUS = "REQUESTED";

    /**
     * The answer format of a review, appended to the agent's fixed system prompt. The ids are put into the
     * question only after they were parsed as numbers, so the question carries no free text from the caller.
     */
    static final String INSTRUCTIONS = """
            本次任务：评估一笔融资申请能否批准。你只给建议，是否批准由资金方人工确认后执行。
            先用工具查清事实，最后只输出一个 JSON 对象，不要输出其他文字，格式：
            {"evidence":[{"tool":"工具名","field":"工具结果里的字段名","value":"该字段的原值"}],
             "summary":"一段中文结论","recommendation":"APPROVE 或 REJECT 或 MANUAL_REVIEW",
             "riskLevel":"LOW 或 MEDIUM 或 HIGH","reasons":["理由，最重要的在前，最多 5 条"]}
            要求：字段按上面的顺序输出，先列依据再下结论；每条依据的 value 只写一个数字或一段文字（不要数组或对象），
            必须原样抄自该工具本次返回的结果，值为空的字段不要引用，最多 8 条。
            对账没有差异时结果里没有 paymentDue，不要引用它。
            查对账时，把本次应收账款的 id 作为 receivableId 传给 getLatestReconciliation。
            按顺序判断，命中哪条就给哪个建议，不再看后面的：
            1. REJECT：付款已逾期（paymentDue 为 OVERDUE），或融资金额超过应收金额或制度规定的比例上限。
               即使同时命中第 2 条（例如还有超温）也给 REJECT。
            2. MANUAL_REVIEW：工具查询失败、必需的事实查不到或互相矛盾；存证核验不一致；应收未确权；
               有超温读数，而制度没有给出允许的条数上限；
               对账有尚未说明的差异；paymentDue 为 UNKNOWN；制度要求人工复核或降额。在理由里说明缺什么或要复核什么。
            3. APPROVE：以上都没有。
            批次有超温读数时，除了融资比例，还要单独问 askPolicy 超温批次怎么处理、超温读数的上限是几条。
            和制度的上限或阈值比较数字（融资占应收的比例、单个窗口的超温读数条数等）时，调用 compareWithLimit，
            只按它的 relation 和 exceeds 下结论，不要自己比较；limit 只能是 askPolicy 查到的数字，不能自己设。
            制度没有写融资比例上限时，只要融资金额不超过应收金额就算符合，不要为此调用 compareWithLimit，也不算事实查不到。
            制度的阈值按字面执行：没有超过就是符合，刚好等于上限也是符合，不因为“接近阈值”或“没有余量”改变建议。
            relation 为 EQUAL 时，制度写“超过”才适用的复核或降额要求不触发，这是明确的结论，不是解释模糊，不要为此给 MANUAL_REVIEW。
            MISSING_PAYMENT 的 paymentDue 为 NOT_YET_DUE 时，未付款是应收未到期的正常状态，不算风险，也不能作为 REJECT 或 MANUAL_REVIEW 的理由。
            订单状态为 RECEIVED 表示已收货，没有另查收货单不算事实不足。
            riskLevel：REJECT 或存证核验不一致为 HIGH，其他 MANUAL_REVIEW 为 MEDIUM，APPROVE 为 LOW。
            """;

    private static final Logger log = LoggerFactory.getLogger(FinancingReviewService.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final ScfCoreApi scf;
    private final AgentRunService agent;
    private final ProposalStore store;
    private final ScfDecisionClient decisions;
    private final ReviewProperties properties;
    private final Clock clock;

    FinancingReviewService(ScfCoreApi scf, AgentRunService agent, ProposalStore store, ScfDecisionClient decisions,
            ReviewProperties properties, Clock clock) {
        this.scf = scf;
        this.agent = agent;
        this.store = store;
        this.decisions = decisions;
        this.properties = properties;
        this.clock = clock;
    }

    /** A proposal and whether this call created it (false: the request id was seen before). */
    record Reviewed(Proposal proposal, boolean created) {
    }

    /**
     * Idempotent by (caller, {@code requestId}): a repeat returns the stored proposal without a new run. Two
     * concurrent first calls may both run the agent; the second insert loses on the unique key and returns
     * the first one's proposal.
     */
    Reviewed review(Caller funder, String requestId, long receivableId, long financingId) {
        funder.requireFunder();
        var existing = store.findByRequest(funder.id(), requestId);
        if (existing.isPresent()) {
            return new Reviewed(sameRequest(existing.get(), receivableId, financingId), false);
        }
        FinancingView financing = readFinancing(receivableId, financingId);
        if (!REVIEWABLE_STATUS.equals(financing.status())) {
            throw new BusinessException(RiskAgentErrorCode.FINANCING_NOT_REVIEWABLE);
        }
        if (financing.amount() == null || financing.updatedAt() == null) {
            throw new BusinessException(RiskAgentErrorCode.SCF_CORE_UNAVAILABLE);
        }
        String question = "请评估应收 " + receivableId + " 下的融资 " + financingId + " 能否批准。";
        AgentRunService.AgentRun run = agent.runFinancingReview(question, INSTRUCTIONS, funder.id());
        RiskAdvice advice = AdviceParser.parse(run.result(), receivableId, financingId);
        Instant now = clock.instant();
        Proposal pending = new Proposal(0, funder.id(), requestId, run.runId(), receivableId, financingId,
                new Proposal.Snapshot(financing.status(), financing.amount(), financing.updatedAt()),
                advice.recommendation(), JSON.writeValueAsString(advice), Status.PENDING,
                now.plus(properties.proposalTtl()), null, null, null, null, now, null);
        try {
            Proposal stored = store.insert(pending);
            log.info("risk review proposed proposalId={} runId={} financingId={} recommendation={} downgrade={}",
                    stored.id(), run.runId(), financingId, advice.recommendation(), advice.downgrade());
            return new Reviewed(stored, true);
        } catch (DuplicateKeyException e) {
            Proposal first = store.findByRequest(funder.id(), requestId).orElseThrow(() -> e);
            return new Reviewed(sameRequest(first, receivableId, financingId), false);
        }
    }

    Proposal find(Caller funder, long id) {
        funder.requireFunder();
        return store.find(id).orElseThrow(() -> new BusinessException(RiskAgentErrorCode.PROPOSAL_NOT_FOUND));
    }

    /**
     * A person's decision. Repeating the same decision is safe at every point: a CONFIRMED proposal answers
     * as it is, and a DECIDING one (scf-core's answer was lost) retries with the same scf-core idempotency key.
     */
    Proposal decide(Caller funder, long id, Decision decision, String reason) {
        Proposal p = find(funder, id);
        switch (p.status()) {
            case CONFIRMED -> {
                if (p.decision() == decision) {
                    return p;
                }
                throw new BusinessException(RiskAgentErrorCode.PROPOSAL_DECIDED);
            }
            case DECIDING -> {
                if (p.decision() != decision || !funder.id().equals(p.decidedBy())) {
                    throw new BusinessException(RiskAgentErrorCode.PROPOSAL_BUSY);
                }
                // A retry after a lost answer: the financing may already show this very decision, so the
                // snapshot check would wrongly call it stale. scf-core's idempotency key settles it instead.
                return execute(funder, p, decision);
            }
            case STALE -> throw new BusinessException(RiskAgentErrorCode.PROPOSAL_STALE);
            case EXPIRED -> throw new BusinessException(RiskAgentErrorCode.PROPOSAL_EXPIRED);
            case PENDING -> {
                // checked below
            }
        }
        Instant now = clock.instant();
        if (!now.isBefore(p.expiresAt())) {
            store.markExpired(id);
            throw new BusinessException(RiskAgentErrorCode.PROPOSAL_EXPIRED);
        }
        String why = reason == null || reason.isBlank() ? null : reason.trim();
        if (p.overrides(decision) && why == null) {
            throw new BusinessException(RiskAgentErrorCode.REASON_REQUIRED);
        }
        FinancingView current = readFinancing(p.receivableId(), p.financingId());
        if (!p.snapshot().matches(current.status(), current.amount(), current.updatedAt())) {
            if (!store.markStale(id, Status.PENDING, now)) {
                // Another funder claimed it meanwhile and their decision changed the financing: theirs stands.
                throw new BusinessException(RiskAgentErrorCode.PROPOSAL_BUSY);
            }
            log.info("risk review stale proposalId={} financingId={} status={}", id, p.financingId(), current.status());
            throw new BusinessException(RiskAgentErrorCode.PROPOSAL_STALE);
        }
        if (!store.claim(id, decision, funder.id(), why, now)) {
            throw new BusinessException(RiskAgentErrorCode.PROPOSAL_BUSY);
        }
        return execute(funder, p, decision);
    }

    private Proposal execute(Caller funder, Proposal p, Decision decision) {
        FinancingView result;
        try {
            result = decisions.decide(funder, p, decision);
        } catch (RestClientResponseException e) {
            int status = e.getStatusCode().value();
            log.info("risk review decision refused proposalId={} decision={} scfStatus={}", p.id(), decision, status);
            if (status == 401 || status == 403) {
                store.release(p.id());
                throw new BusinessException(CommonErrorCode.FORBIDDEN);
            }
            if (status >= 500) {
                throw new BusinessException(RiskAgentErrorCode.SCF_CORE_UNAVAILABLE);
            }
            store.markStale(p.id(), Status.DECIDING, clock.instant());
            throw new BusinessException(RiskAgentErrorCode.PROPOSAL_STALE);
        } catch (RestClientException e) {
            throw new BusinessException(RiskAgentErrorCode.SCF_CORE_UNAVAILABLE);
        }
        String scfStatus = result == null ? null : result.status();
        store.confirm(p.id(), scfStatus, clock.instant());
        log.info("risk review decided proposalId={} decision={} by={} override={} scfStatus={}", p.id(), decision,
                funder.id(), p.overrides(decision), scfStatus);
        return store.find(p.id()).orElseThrow();
    }

    private static Proposal sameRequest(Proposal p, long receivableId, long financingId) {
        if (p.receivableId() != receivableId || p.financingId() != financingId) {
            throw new BusinessException(CommonErrorCode.DUPLICATE_REQUEST);
        }
        return p;
    }

    private FinancingView readFinancing(long receivableId, long financingId) {
        try {
            FinancingView view = scf.financing(Long.toString(receivableId), Long.toString(financingId));
            if (view == null) {
                throw new BusinessException(RiskAgentErrorCode.SCF_CORE_UNAVAILABLE);
            }
            return view;
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 404) {
                throw new BusinessException(CommonErrorCode.NOT_FOUND, "Financing not found");
            }
            throw new BusinessException(RiskAgentErrorCode.SCF_CORE_UNAVAILABLE);
        } catch (RestClientException e) {
            throw new BusinessException(RiskAgentErrorCode.SCF_CORE_UNAVAILABLE);
        }
    }
}
