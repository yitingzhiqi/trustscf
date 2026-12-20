package io.github.yitingzhiqi.trustscf.iot.ingest.verify;

/** Asks the ledger whether a hash is the one anchored under a business key. */
interface LedgerVerifier {

    enum Status { MATCH, MISMATCH, NOT_ANCHORED }

    /** @param onChainHash hex hash on chain; null when nothing is anchored */
    record Outcome(Status status, String onChainHash) {
    }

    Outcome verify(String businessKey, String hexHash);
}
