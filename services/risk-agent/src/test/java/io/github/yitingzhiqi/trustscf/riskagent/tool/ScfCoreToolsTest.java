package io.github.yitingzhiqi.trustscf.riskagent.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.common.ai.AgentToolException;
import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp;
import io.github.yitingzhiqi.trustscf.riskagent.FakeHttp.Reply;
import io.github.yitingzhiqi.trustscf.riskagent.scf.ScfCoreApi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** How scf-core answers become what the model sees. */
class ScfCoreToolsTest {

    private FakeHttp scf;
    private ScfCoreTools tools;

    @BeforeEach
    void setUp() {
        scf = new FakeHttp();
        tools = new ScfCoreTools(TestClients.proxy(ScfCoreApi.class, scf));
    }

    @AfterEach
    void tearDown() {
        scf.close();
    }

    @Test
    void readsTheReceivable() {
        scf.then(Reply.ok(FakeHttp.RECEIVABLE_42));

        ScfCoreApi.ReceivableView view = tools.getReceivable(" 42 ");

        assertThat(view.receivableNo()).isEqualTo("AR-2026-0042");
        assertThat(view.status()).isEqualTo("CONFIRMED");
        assertThat(view.debtorId()).isEqualTo("BUYER:001");
        assertThat(scf.requests().getFirst().path()).isEqualTo("/api/scf/receivables/42");
    }

    @Test
    void malformedIdNeverReachesScfCore() {
        for (String bad : new String[] {"", "abc", "-1", "0", "1/../../orders", "12345678901234567890"}) {
            assertThatThrownBy(() -> tools.getReceivable(bad)).isInstanceOf(AgentToolException.class)
                    .hasMessage("receivableId must be a decimal number string");
        }
        assertThatThrownBy(() -> tools.getReceivable(null)).isInstanceOf(AgentToolException.class);
        assertThat(scf.requests()).isEmpty();
    }

    @Test
    void statusCodesBecomeShortMessages() {
        scf.then(new Reply(404, "{}")).then(new Reply(403, "{}")).then(new Reply(500, "{\"detail\":\"db down\"}"));

        assertThatThrownBy(() -> tools.getReceivable("1")).hasMessage("receivable 1 not found");
        assertThatThrownBy(() -> tools.getReceivable("2")).hasMessage("the risk agent may not read receivable 2");
        assertThatThrownBy(() -> tools.getReceivable("3"))
                .hasMessage("scf-core is temporarily unavailable; try later");
    }

    @Test
    void unreachableScfCoreIsTemporary() {
        scf.close();
        assertThatThrownBy(() -> tools.getReceivable("1")).isInstanceOf(AgentToolException.class)
                .hasMessage("scf-core is temporarily unavailable; try later");
    }

    @Test
    void readsTheOrderWithItsBatch() {
        scf.then(Reply.ok("""
                {"id":"41","orderNo":"PO-41","batchNo":"BATCH-001","buyerId":"BUYER:001","supplierId":"SUPPLIER:001",
                 "sku":"FRUIT-CHERRY","quantity":100,"unitPrice":1000.00,"currency":"CNY","paymentTermDays":90,
                 "status":"RECEIVED","version":3,"shippedAt":"2026-12-01T00:00:00Z","createdAt":"2026-11-30T00:00:00Z"}
                """));

        ScfCoreApi.OrderView order = tools.getOrder("41");

        assertThat(order.batchNo()).isEqualTo("BATCH-001");
        assertThat(order.status()).isEqualTo("RECEIVED");
        assertThat(scf.requests().getFirst().path()).isEqualTo("/api/scf/orders/41");
    }

    @Test
    void readsTheGoodsReceiptAndItsReceivable() {
        scf.then(Reply.ok("""
                {"id":"43","orderId":"41","receivedQuantity":98,"amount":98000.00,"receivedAt":"2026-12-03T00:00:00Z",
                 "receivable":%s}
                """.formatted(FakeHttp.RECEIVABLE_42)));

        ScfCoreApi.ReceiptView receipt = tools.getGoodsReceipt("41");

        assertThat(receipt.receivedQuantity()).isEqualTo(98);
        assertThat(receipt.receivable().receivableNo()).isEqualTo("AR-2026-0042");
        assertThat(scf.requests().getFirst().path()).isEqualTo("/api/scf/orders/41/receipt");
    }

    @Test
    void readsOneFinancingOfAReceivable() {
        scf.then(Reply.ok("""
                {"id":"77","financingNo":"FIN-77","receivableId":"42","applicationRef":"APP-1","amount":80000.00,
                 "status":"REQUESTED","createdAt":"2026-12-04T00:00:00Z","updatedAt":"2026-12-04T00:00:00Z"}
                """)).then(new Reply(404, "{}"));

        assertThat(tools.getFinancing("42", "77").status()).isEqualTo("REQUESTED");
        assertThat(scf.requests().getFirst().path()).isEqualTo("/api/scf/receivables/42/financings/77");
        assertThatThrownBy(() -> tools.getFinancing("42", "78")).hasMessage("financing 78 of receivable 42 not found");
    }

    @Test
    void everyIdIsCheckedBeforeAnyRequest() {
        assertThatThrownBy(() -> tools.getOrder("41/receipt")).hasMessage("orderId must be a decimal number string");
        assertThatThrownBy(() -> tools.getGoodsReceipt("x")).hasMessage("orderId must be a decimal number string");
        assertThatThrownBy(() -> tools.getFinancing("42", "../approval"))
                .hasMessage("financingId must be a decimal number string");
        assertThatThrownBy(() -> tools.getFinancing(null, "1"))
                .hasMessage("receivableId must be a decimal number string");
        assertThat(scf.requests()).isEmpty();
    }

    @Test
    void anOrderNotYetReceivedHasNoReceipt() {
        scf.then(new Reply(404, "{\"detail\":\"This order has no goods receipt\"}"));
        assertThatThrownBy(() -> tools.getGoodsReceipt("41")).isInstanceOf(AgentToolException.class)
                .hasMessage("goods receipt of order 41 not found");
    }
}
