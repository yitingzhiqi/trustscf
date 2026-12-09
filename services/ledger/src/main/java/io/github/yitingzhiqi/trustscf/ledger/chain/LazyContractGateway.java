package io.github.yitingzhiqi.trustscf.ledger.chain;

import io.github.yitingzhiqi.trustscf.ledger.api.LedgerUnavailableException;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Connects to the chain on first use instead of at start-up, and tries again on the next call when
 * connecting fails. Without it the service could not start while the chain is down, which is
 * exactly when it has to keep accepting writes into the message table.
 */
public final class LazyContractGateway implements ContractGateway, AutoCloseable {

    private final Supplier<ContractGateway> connector;
    private final Runnable onClose;
    private volatile ContractGateway delegate;

    public LazyContractGateway(Supplier<ContractGateway> connector, Runnable onClose) {
        this.connector = Objects.requireNonNull(connector, "connector");
        this.onClose = Objects.requireNonNull(onClose, "onClose");
    }

    @Override
    public WriteOutcome send(String method, List<Object> params) {
        return gateway().send(method, params);
    }

    @Override
    public List<Object> call(String method, List<Object> params) {
        return gateway().call(method, params);
    }

    private ContractGateway gateway() {
        ContractGateway current = delegate;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            if (delegate == null) {
                try {
                    delegate = connector.get();
                } catch (LedgerUnavailableException e) {
                    throw e;
                } catch (RuntimeException e) {
                    throw new LedgerUnavailableException("Cannot connect to the chain", e);
                }
            }
            return delegate;
        }
    }

    @Override
    public void close() {
        onClose.run();
    }
}
