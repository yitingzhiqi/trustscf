package io.github.yitingzhiqi.trustscf.riskagent.review;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.dao.DuplicateKeyException;

/** {@link ProposalStore} with the same conditional transitions as the MySQL one, for tests without containers. */
public final class InMemoryProposalStore implements ProposalStore {

    private final Map<Long, Proposal> rows = new ConcurrentHashMap<>();
    private final AtomicLong ids = new AtomicLong();

    @Override
    public synchronized Proposal insert(Proposal p) {
        if (findByRequest(p.requestedBy(), p.requestId()).isPresent()) {
            throw new DuplicateKeyException("uk_ra_proposal_request");
        }
        long id = ids.incrementAndGet();
        Proposal row = new Proposal(id, p.requestedBy(), p.requestId(), p.runId(), p.receivableId(), p.financingId(),
                p.snapshot(), p.recommendation(), p.adviceJson(), Proposal.Status.PENDING, p.expiresAt(), null, null,
                null, null, p.createdAt(), null);
        rows.put(id, row);
        return row;
    }

    @Override
    public Optional<Proposal> find(long id) {
        return Optional.ofNullable(rows.get(id));
    }

    @Override
    public Optional<Proposal> findByRequest(String requestedBy, String requestId) {
        return rows.values().stream()
                .filter(p -> p.requestedBy().equals(requestedBy) && p.requestId().equals(requestId)).findFirst();
    }

    @Override
    public synchronized boolean claim(long id, Proposal.Decision decision, String decidedBy, String reason,
            Instant now) {
        Proposal p = rows.get(id);
        if (p == null || p.status() != Proposal.Status.PENDING || !p.expiresAt().isAfter(now)) {
            return false;
        }
        rows.put(id, with(p, Proposal.Status.DECIDING, decision, decidedBy, reason, null, now));
        return true;
    }

    @Override
    public synchronized boolean confirm(long id, String scfStatus, Instant now) {
        Proposal p = rows.get(id);
        if (p == null || p.status() != Proposal.Status.DECIDING) {
            return false;
        }
        rows.put(id, with(p, Proposal.Status.CONFIRMED, p.decision(), p.decidedBy(), p.decisionReason(), scfStatus, now));
        return true;
    }

    @Override
    public synchronized boolean release(long id) {
        Proposal p = rows.get(id);
        if (p == null || p.status() != Proposal.Status.DECIDING) {
            return false;
        }
        rows.put(id, with(p, Proposal.Status.PENDING, null, null, null, null, null));
        return true;
    }

    @Override
    public synchronized boolean markStale(long id, Instant now) {
        Proposal p = rows.get(id);
        if (p == null || p.status() != Proposal.Status.PENDING && p.status() != Proposal.Status.DECIDING) {
            return false;
        }
        rows.put(id, with(p, Proposal.Status.STALE, p.decision(), p.decidedBy(), p.decisionReason(), null, now));
        return true;
    }

    @Override
    public synchronized boolean markExpired(long id) {
        Proposal p = rows.get(id);
        if (p == null || p.status() != Proposal.Status.PENDING) {
            return false;
        }
        rows.put(id, with(p, Proposal.Status.EXPIRED, null, null, null, null, null));
        return true;
    }

    public void clear() {
        rows.clear();
    }

    private static Proposal with(Proposal p, Proposal.Status status, Proposal.Decision decision, String by,
            String reason, String scfStatus, Instant decidedAt) {
        return new Proposal(p.id(), p.requestedBy(), p.requestId(), p.runId(), p.receivableId(), p.financingId(),
                p.snapshot(), p.recommendation(), p.adviceJson(), status, p.expiresAt(), decision, by, reason, scfStatus,
                p.createdAt(), decidedAt);
    }
}
