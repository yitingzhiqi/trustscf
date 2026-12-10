package io.github.yitingzhiqi.trustscf.knowledge.anchor;

import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentIds;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentRepository;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentVersion;
import io.github.yitingzhiqi.trustscf.ledger.api.AnchorRequest;
import io.github.yitingzhiqi.trustscf.ledger.api.BusinessKey;
import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import io.github.yitingzhiqi.trustscf.ledger.api.LedgerUnavailableException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Hands PENDING versions to the ledger (ADR-0015). The version row is its own outbox entry: a dispatcher
 * first claims it with a lease (a conditional update), so two instances never send the same row at once,
 * then records SUBMITTED, REJECTED or the next attempt. A crash between sending and recording only causes
 * a resend after the lease, which the ledger answers as a duplicate.
 */
public class AnchorDispatcher {

    private static final Logger log = LoggerFactory.getLogger(AnchorDispatcher.class);

    private final DocumentRepository versions;
    private final LedgerClient ledger;
    private final AnchorBackoff backoff;
    private final Duration lease;
    private final Clock clock;

    public AnchorDispatcher(DocumentRepository versions, LedgerClient ledger, Duration initialBackoff,
            Duration maxBackoff, Duration lease, Clock clock) {
        this.versions = versions;
        this.ledger = ledger;
        this.backoff = new AnchorBackoff(initialBackoff, maxBackoff);
        this.lease = lease;
        this.clock = clock;
    }

    /** Sends up to {@code limit} due versions; returns how many were due. */
    public int dispatchDue(int limit) {
        var due = versions.findDueForAnchoring(clock.instant(), limit);
        for (DocumentVersion v : due) {
            dispatch(v);
        }
        return due.size();
    }

    /**
     * Sends one version if it is still PENDING and due, and returns its state afterwards. Never throws for
     * a ledger outcome: an outage leaves the version PENDING with a later attempt time.
     */
    public DocumentVersion dispatch(DocumentVersion version) {
        Instant now = clock.instant();
        if (!versions.claimForAnchoring(version.id(), now, now.plus(lease))) {
            // Not due, already handed over, or another instance holds the lease.
            return versions.findById(version.id()).orElse(version);
        }
        int attempt = version.anchorAttempts() + 1;
        try {
            String key = DocumentIds.anchorKey(version.docId(), version.version());
            long messageId = ledger.submitAnchor(new AnchorRequest(BusinessKey.of(key),
                    Digest.ofHex(version.contentHash())));
            versions.markSubmitted(version.id(), attempt, messageId, clock.instant());
            log.info("Document {} v{} handed to the ledger as message {} ({})", version.docId(), version.version(),
                    messageId, version.anchorKey());
        } catch (LedgerRejectedException e) {
            versions.markRejected(version.id(), attempt, e.errorCode());
            log.warn("Ledger refused the anchor of document {} v{} ({}): {}", version.docId(), version.version(),
                    version.anchorKey(), e.errorCode());
        } catch (LedgerUnavailableException e) {
            Instant next = clock.instant().plus(backoff.after(attempt));
            versions.markRetry(version.id(), attempt, next, "LEDGER_UNAVAILABLE");
            log.warn("Ledger unavailable for document {} v{}, attempt {}; next try at {}: {}", version.docId(),
                    version.version(), attempt, next, e.getMessage());
        }
        return versions.findById(version.id()).orElse(version);
    }
}
