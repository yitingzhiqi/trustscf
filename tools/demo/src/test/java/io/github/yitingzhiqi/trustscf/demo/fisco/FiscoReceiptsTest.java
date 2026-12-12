package io.github.yitingzhiqi.trustscf.demo.fisco;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.p1demo.Api;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

class FiscoReceiptsTest {

    private static final String TX = "0x" + "ab".repeat(32);

    @Test
    void defaultsToMemoryAndAcceptsBothModes() {
        assertThat(ChainMode.parse(null)).isEqualTo(ChainMode.MEMORY);
        assertThat(ChainMode.parse("memory")).isEqualTo(ChainMode.MEMORY);
        assertThat(ChainMode.parse("fisco")).isEqualTo(ChainMode.FISCO);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "FISCO", "other"})
    void rejectsUnknownModes(String value) {
        assertThatThrownBy(() -> ChainMode.parse(value)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void checksSameKeyInMessageOrderAndAllowsEqualBlocksAndIndependentReceipts() {
        FiscoReceipts.verify(List.of(row(5, "A", "STATE_CHANGE", 8), row(4, "A", "STATE_CHANGE", 8),
                row(3, "B", "STATE_CHANGE", 2), row(2, "A", "STATE_CHANGE", 7), row(1, "A", "ANCHOR", 20)));
    }

    @Test
    void rejectsADecreasingBlockForTheSameKey() {
        assertThatThrownBy(() -> FiscoReceipts.verify(List.of(row(2, "A", "STATE_CHANGE", 7),
                row(1, "A", "STATE_CHANGE", 8)))).isInstanceOf(Api.DemoException.class).hasMessageContaining("8 -> 7");
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1})
    void rejectsNonPositiveHeights(long block) {
        assertThatThrownBy(() -> FiscoReceipts.verify(List.of(row(1, "A", "ANCHOR", block))))
                .isInstanceOf(Api.DemoException.class).hasMessageContaining("positive FISCO block number");
    }

    @Test
    void rejectsFractionalHeight() {
        var receipt = row(1, "A", "ANCHOR", 1);
        receipt.put("blockNumber", 1.5);
        assertThatThrownBy(() -> FiscoReceipts.verify(List.of(receipt)))
                .isInstanceOf(Api.DemoException.class).hasMessageContaining("positive FISCO block number");
    }

    @ParameterizedTest
    @ValueSource(strings = {"mem-1", "0x1234", "0xABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz012345678901"})
    void rejectsInvalidTransactionHashes(String txHash) {
        var receipt = row(1, "A", "ANCHOR", 1);
        receipt.put("txHash", txHash);
        assertThatThrownBy(() -> FiscoReceipts.verify(List.of(receipt)))
                .isInstanceOf(Api.DemoException.class).hasMessageContaining("transaction hash");
    }

    @Test
    void requiresTheReceiptForTheExpectedKeyAndHash() {
        ObjectNode receipt = row(2, "A", "ANCHOR", 1);
        receipt.put("hash", "expected");
        JsonNode receipts = Api.JSON.createArrayNode().add(row(1, "A", "ANCHOR", 1)).add(receipt);
        assertThat(FiscoReceipts.requireReceipt(receipts, "A", "expected")).isSameAs(receipt);
        assertThatThrownBy(() -> FiscoReceipts.requireReceipt(receipts, "A", "missing"))
                .isInstanceOf(Api.DemoException.class).hasMessageContaining("No matching successful FISCO receipt");
    }

    private static ObjectNode row(long id, String key, String kind, long block) {
        return Api.JSON.createObjectNode().put("businessKey", key).put("messageId", id).put("kind", kind)
                .put("blockNumber", block).put("txHash", TX);
    }
}
