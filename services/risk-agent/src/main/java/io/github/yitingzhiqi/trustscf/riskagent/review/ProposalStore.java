package io.github.yitingzhiqi.trustscf.riskagent.review;

import java.time.Instant;
import java.util.Optional;

/**
 * Persistence of {@link Proposal}s. Every state change is a conditional update on the current status, so two
 * funders deciding at once cannot both win: the loser's update matches no row.
 */
public interface ProposalStore {

    /**
     * Inserts a PENDING proposal and returns it with its id.
     *
     * @throws org.springframework.dao.DuplicateKeyException when the caller already used this request id
     */
    Proposal insert(Proposal pending);

    Optional<Proposal> find(long id);

    Optional<Proposal> findByRequest(String requestedBy, String requestId);

    /** PENDING and unexpired → DECIDING with the decision. False when someone else got there first or it expired. */
    boolean claim(long id, Proposal.Decision decision, String decidedBy, String reason, Instant now);

    /** DECIDING → CONFIRMED with what scf-core answered. */
    boolean confirm(long id, String scfStatus, Instant now);

    /** DECIDING → PENDING: scf-core refused the funder (403), so the proposal is open again for someone allowed. */
    boolean release(long id);

    /**
     * {@code from} → STALE. A snapshot check passes PENDING, so it can never take a proposal away from the
     * funder whose decision is in flight (DECIDING); only that funder, told 409 by scf-core, passes DECIDING.
     */
    boolean markStale(long id, Proposal.Status from, Instant now);

    /** PENDING → EXPIRED. */
    boolean markExpired(long id);
}
