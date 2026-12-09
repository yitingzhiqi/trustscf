package io.github.yitingzhiqi.trustscf.ledger;

import io.github.yitingzhiqi.trustscf.ledger.api.AnchorReceipt;
import io.github.yitingzhiqi.trustscf.ledger.api.AnchorRequest;
import io.github.yitingzhiqi.trustscf.ledger.api.BusinessKey;
import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import io.github.yitingzhiqi.trustscf.ledger.api.LedgerEvent;
import io.github.yitingzhiqi.trustscf.ledger.api.LedgerService;
import io.github.yitingzhiqi.trustscf.ledger.api.LedgerUnavailableException;
import io.github.yitingzhiqi.trustscf.ledger.api.StateChangeRequest;
import io.github.yitingzhiqi.trustscf.ledger.api.TxReceipt;
import io.github.yitingzhiqi.trustscf.ledger.api.VerifyResult;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The reference ledger with a switch that simulates a chain outage, and a counter of writes that
 * reached the chain. Integration tests use it to prove "accepted while down, written after
 * recovery" and "a duplicate never reaches the chain twice".
 */
public final class FlakyLedgerService implements LedgerService {

    private final LedgerService delegate;
    private volatile boolean available = true;
    private final AtomicInteger writes = new AtomicInteger();

    public FlakyLedgerService(LedgerService delegate) {
        this.delegate = delegate;
    }

    public void setAvailable(boolean available) {
        this.available = available;
    }

    /** Writes the chain accepted (including idempotent replays it answered with applied=false). */
    public int writes() {
        return writes.get();
    }

    public void resetWrites() {
        writes.set(0);
    }

    private void checkUp() {
        if (!available) {
            throw new LedgerUnavailableException("Simulated chain outage", null);
        }
    }

    @Override
    public AnchorReceipt anchorHash(AnchorRequest request) {
        checkUp();
        writes.incrementAndGet();
        return delegate.anchorHash(request);
    }

    @Override
    public VerifyResult verifyHash(BusinessKey businessKey, Digest hash) {
        checkUp();
        return delegate.verifyHash(businessKey, hash);
    }

    @Override
    public TxReceipt recordStateChange(StateChangeRequest request) {
        checkUp();
        writes.incrementAndGet();
        return delegate.recordStateChange(request);
    }

    @Override
    public List<LedgerEvent> queryHistory(BusinessKey businessKey) {
        checkUp();
        return delegate.queryHistory(businessKey);
    }
}
