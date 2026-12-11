package io.github.yitingzhiqi.trustscf.riskagent.review;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import io.github.yitingzhiqi.trustscf.riskagent.RiskAgentErrorCode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Financing reviews and their human decision (T303). All three endpoints are for a {@code FUNDER} only, as
 * gateway-edge vouches for them in {@code X-Caller-Id} / {@code X-Caller-Roles}.
 *
 * <ul>
 *   <li>{@code POST /api/risk-agent/financing-reviews} (header {@code Idempotency-Key}): run the agent on one
 *       financing; 201 with a PENDING proposal, 200 with the same proposal on a repeat.</li>
 *   <li>{@code GET /api/risk-agent/proposals/{id}}</li>
 *   <li>{@code POST /api/risk-agent/proposals/{id}/decision}: approve or reject; scf-core carries it out.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/risk-agent")
class ProposalController {

    static final String IDEMPOTENCY_KEY = "Idempotency-Key";

    /** scf-core ids are 64-bit numbers, sent as strings like everywhere else in the platform. */
    static final String ID = "[1-9][0-9]{0,18}";

    /** Same rule as scf-core's idempotency keys: 1-128 visible ASCII characters. */
    private static final java.util.regex.Pattern REQUEST_ID = java.util.regex.Pattern.compile("[\\x21-\\x7E]{1,128}");

    private static final JsonMapper JSON = JsonMapper.builder().build();

    record ReviewBody(@NotBlank @Pattern(regexp = ID) String receivableId,
            @NotBlank @Pattern(regexp = ID) String financingId) {
    }

    record DecisionBody(@NotNull Proposal.Decision decision, @Size(max = 500) String reason) {
    }

    record SnapshotView(String status, BigDecimal amount, Instant updatedAt) {
    }

    record ProposalView(String id, String runId, String receivableId, String financingId, Proposal.Status status,
            RiskAdvice.Recommendation recommendation, JsonNode advice, SnapshotView financingAtReview,
            Instant expiresAt, Proposal.Decision decision, String decidedBy, String decisionReason,
            Boolean overridesAdvice, String financingStatusAfterDecision, Instant createdAt, Instant decidedAt) {

        static ProposalView of(Proposal p) {
            return new ProposalView(Long.toString(p.id()), p.runId(), Long.toString(p.receivableId()),
                    Long.toString(p.financingId()), p.status(), p.recommendation(), JSON.readTree(p.adviceJson()),
                    new SnapshotView(p.snapshot().status(), p.snapshot().amount(), p.snapshot().updatedAt()),
                    p.expiresAt(), p.decision(), p.decidedBy(), p.decisionReason(),
                    p.decision() == null ? null : p.overrides(p.decision()), p.scfStatus(), p.createdAt(),
                    p.decidedAt());
        }
    }

    private final FinancingReviewService reviews;

    ProposalController(FinancingReviewService reviews) {
        this.reviews = reviews;
    }

    @PostMapping("/financing-reviews")
    ResponseEntity<ProposalView> review(@RequestHeader(name = Caller.ID_HEADER, required = false) String callerId,
            @RequestHeader(name = Caller.ROLES_HEADER, required = false) String roles,
            @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String requestId,
            @Valid @RequestBody ReviewBody body) {
        Caller funder = Caller.of(callerId, roles).requireFunder();
        if (requestId == null || !REQUEST_ID.matcher(requestId).matches()) {
            throw new BusinessException(CommonErrorCode.IDEMPOTENCY_KEY_MISSING);
        }
        var reviewed = reviews.review(funder, requestId, bodyId(body.receivableId()), bodyId(body.financingId()));
        return ResponseEntity.status(reviewed.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(ProposalView.of(reviewed.proposal()));
    }

    @GetMapping("/proposals/{id}")
    ProposalView get(@RequestHeader(name = Caller.ID_HEADER, required = false) String callerId,
            @RequestHeader(name = Caller.ROLES_HEADER, required = false) String roles, @PathVariable String id) {
        return ProposalView.of(reviews.find(Caller.of(callerId, roles), proposalId(id)));
    }

    @PostMapping("/proposals/{id}/decision")
    ProposalView decide(@RequestHeader(name = Caller.ID_HEADER, required = false) String callerId,
            @RequestHeader(name = Caller.ROLES_HEADER, required = false) String roles, @PathVariable String id,
            @Valid @RequestBody DecisionBody body) {
        return ProposalView.of(reviews.decide(Caller.of(callerId, roles), proposalId(id), body.decision(),
                body.reason()));
    }

    /** A path id that is not a positive 64-bit number names no proposal. */
    private static long proposalId(String id) {
        Long value = parse(id);
        if (value == null) {
            throw new BusinessException(RiskAgentErrorCode.PROPOSAL_NOT_FOUND);
        }
        return value;
    }

    /** The pattern allows 19 digits; above {@link Long#MAX_VALUE} it is still the caller's mistake (400). */
    private static long bodyId(String id) {
        Long value = parse(id);
        if (value == null) {
            throw new BusinessException(CommonErrorCode.VALIDATION_FAILED, "ids must be positive 64-bit numbers");
        }
        return value;
    }

    private static Long parse(String id) {
        if (!id.matches(ID)) {
            return null;
        }
        try {
            return Long.parseLong(id);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
