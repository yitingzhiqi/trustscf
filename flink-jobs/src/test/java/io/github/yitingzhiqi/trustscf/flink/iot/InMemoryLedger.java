package io.github.yitingzhiqi.trustscf.flink.iot;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Test double with the ledger's documented anchor semantics (services/ledger/README.md): idempotent by
 * (business key, hash), another hash under a key is a conflict. The HTTP mapping is tested separately in
 * HttpLedgerClientTest, and the IT runs against an HTTP server with the same rules.
 */
final class InMemoryLedger implements LedgerClient {

    private static final Map<String, InMemoryLedger> SHARED = new ConcurrentHashMap<>();

    final Map<String, String> anchors = new ConcurrentHashMap<>();
    final AtomicInteger calls = new AtomicInteger();
    private final AtomicLong ids = new AtomicLong();

    static InMemoryLedger shared(String name) {
        return SHARED.computeIfAbsent(name, n -> new InMemoryLedger());
    }

    static ClientFactory<LedgerClient> sharedFactory(String name) {
        return () -> shared(name);
    }

    @Override
    public synchronized AnchorOutcome anchor(String businessKey, String hashHex) {
        calls.incrementAndGet();
        String existing = anchors.putIfAbsent(businessKey, hashHex);
        if (existing != null && !existing.equals(hashHex)) {
            return new AnchorOutcome(AnchorOutcome.Status.CONFLICT, null, null, HttpLedgerClient.HASH_CONFLICT);
        }
        return new AnchorOutcome(AnchorOutcome.Status.SUCCEEDED, ids.incrementAndGet(), "0xtx", null);
    }

    @Override
    public VerifyOutcome verify(String businessKey, String hashHex) {
        String onChain = anchors.get(businessKey);
        if (onChain == null) {
            return new VerifyOutcome(VerifyOutcome.Status.NOT_ANCHORED, null);
        }
        return new VerifyOutcome(onChain.equals(hashHex) ? VerifyOutcome.Status.MATCH
                : VerifyOutcome.Status.MISMATCH, onChain);
    }

    @Override
    public void close() {
    }
}
