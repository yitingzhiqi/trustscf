package io.github.yitingzhiqi.trustscf.demo.fisco;

import io.github.yitingzhiqi.trustscf.p1demo.Api;
import java.math.BigInteger;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/** Checks successful receipts from the ledger's message endpoint. */
public final class FiscoReceipts {

    public static final String SUCCEEDED_MESSAGES = "/api/ledger/internal/messages?status=SUCCEEDED&limit=500";
    private static final Pattern TX_HASH = Pattern.compile("0x[0-9a-f]{64}");

    private FiscoReceipts() {
    }

    public static void verify(List<JsonNode> messages) {
        if (messages.isEmpty()) {
            throw new Api.DemoException("No successful FISCO receipts for this story");
        }
        var stateChangeHeights = new HashMap<String, BigInteger>();
        for (JsonNode message : messages.stream()
                .sorted(Comparator.comparingLong(row -> row.path("messageId").asLong())).toList()) {
            String key = message.path("businessKey").asString();
            if (!TX_HASH.matcher(message.path("txHash").asString("")).matches()) {
                throw new Api.DemoException("Invalid FISCO transaction hash for " + key);
            }
            JsonNode number = message.path("blockNumber");
            if (!number.isIntegralNumber() || number.bigIntegerValue().signum() <= 0) {
                throw new Api.DemoException("Expected a positive FISCO block number for " + key);
            }
            if ("STATE_CHANGE".equals(message.path("kind").asString())) {
                BigInteger block = number.bigIntegerValue();
                BigInteger previous = stateChangeHeights.put(key, block);
                if (previous != null && block.compareTo(previous) < 0) {
                    throw new Api.DemoException("FISCO block number decreased for " + key + ": " + previous
                            + " -> " + block);
                }
            }
        }
    }

    public static JsonNode requireReceipt(JsonNode receipts, String key, String hash) {
        for (JsonNode receipt : receipts) {
            if (key.equals(receipt.path("businessKey").asString(""))
                    && hash.equals(receipt.path("hash").asString(""))) {
                return receipt;
            }
        }
        throw new Api.DemoException("No matching successful FISCO receipt for " + key);
    }
}
