package io.github.yitingzhiqi.trustscf.scf.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.web.GlobalExceptionHandler;
import io.github.yitingzhiqi.trustscf.scf.ScfErrorCode;
import io.github.yitingzhiqi.trustscf.scf.access.AccessPolicy;
import io.github.yitingzhiqi.trustscf.scf.access.CallerArgumentResolver;
import io.github.yitingzhiqi.trustscf.scf.financing.FinancingService;
import io.github.yitingzhiqi.trustscf.scf.order.OrderService;
import io.github.yitingzhiqi.trustscf.scf.order.OrderStatus;
import io.github.yitingzhiqi.trustscf.scf.order.PurchaseOrder;
import io.github.yitingzhiqi.trustscf.scf.outbox.OutboxOperations;
import io.github.yitingzhiqi.trustscf.scf.receivable.Receivable;
import io.github.yitingzhiqi.trustscf.scf.receivable.ReceivableService;
import io.github.yitingzhiqi.trustscf.scf.receivable.ReceivableStatus;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * T112 access matrix over the real controllers and {@link AccessPolicy}, services mocked: every
 * endpoint × every kind of caller. Every command mock answers 409 (ILLEGAL_TRANSITION), so "reached
 * the service" and "refused at the door" (403/401) can be told apart without a database. The same
 * rules run against MySQL in {@code ScfCoreIT}.
 */
class AccessControlTest {

    // Order 1 and receivable 2 belong to buyer B1 (debtor) and supplier S1 (creditor).
    private static final String BUYER = "B1:BUYER";
    private static final String SUPPLIER = "S1:SUPPLIER";
    private static final String OTHER_BUYER = "B2:BUYER";
    private static final String OTHER_SUPPLIER = "S2:SUPPLIER";
    private static final String BUYER_WITHOUT_ROLE = "B1:";
    private static final String SUPPLIER_POSING_AS_BUYER = "S1:BUYER";
    private static final String FUNDER = "F1:FUNDER";
    private static final String AGENT = "A1:RISK_AGENT";
    private static final String OPERATOR = "O1:OPERATOR";
    private static final List<String> CALLERS = List.of(BUYER, SUPPLIER, OTHER_BUYER, OTHER_SUPPLIER,
            BUYER_WITHOUT_ROLE, SUPPLIER_POSING_AS_BUYER, FUNDER, AGENT, OPERATOR);

    private static final Set<String> READ_ONLY = Set.of("find", "findReceipt", "findByOrder", "findConfirmation");

    private final OrderService orders = mock(OrderService.class);
    private final ReceivableService receivables = mock(ReceivableService.class);
    private final FinancingService financings = mock(FinancingService.class);
    private final OutboxOperations outbox = mock(OutboxOperations.class);
    private final AccessPolicy access = new AccessPolicy(orders, receivables);
    private final MockMvc mvc = MockMvcBuilders
            .standaloneSetup(new OrderController(orders, receivables, access),
                    new ReceivableController(receivables, access), new FinancingController(financings, access),
                    new OutboxOperationsController(outbox, access))
            .setCustomArgumentResolvers(new CallerArgumentResolver())
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

    record Endpoint(String name, HttpMethod method, String path, String body, Set<String> allowed) {
        @Override
        public String toString() {
            return name;
        }
    }

    static List<Endpoint> endpoints() {
        var parties = Set.of(BUYER, SUPPLIER);
        var readers = Set.of(BUYER, SUPPLIER, FUNDER, AGENT);
        String rcv = "/api/scf/receivables/2";
        String fin = rcv + "/financings/3";
        return List.of(
                new Endpoint("place order as B1", HttpMethod.POST, "/api/scf/orders", orderBody("B1"), Set.of(BUYER)),
                new Endpoint("get order", HttpMethod.GET, "/api/scf/orders/1", null, readers),
                new Endpoint("ship", HttpMethod.POST, "/api/scf/orders/1/shipment", null, Set.of(SUPPLIER)),
                new Endpoint("receive", HttpMethod.POST, "/api/scf/orders/1/receipt", "{\"receivedQuantity\":1}",
                        Set.of(BUYER)),
                new Endpoint("get receipt", HttpMethod.GET, "/api/scf/orders/1/receipt", null, readers),
                new Endpoint("cancel order", HttpMethod.POST, "/api/scf/orders/1/cancellation", null, parties),
                new Endpoint("get receivable", HttpMethod.GET, rcv, null, readers),
                new Endpoint("confirm receivable", HttpMethod.POST, rcv + "/confirmation", null, Set.of(BUYER)),
                new Endpoint("cancel receivable", HttpMethod.POST, rcv + "/cancellation", null, Set.of(SUPPLIER)),
                new Endpoint("apply for financing", HttpMethod.POST, rcv + "/financings",
                        "{\"applicationRef\":\"APP-1\",\"amount\":100}", Set.of(SUPPLIER)),
                new Endpoint("get financing", HttpMethod.GET, fin, null, readers),
                new Endpoint("approve", HttpMethod.POST, fin + "/approval", null, Set.of(FUNDER)),
                new Endpoint("reject", HttpMethod.POST, fin + "/rejection", null, Set.of(FUNDER)),
                new Endpoint("prepare disbursement", HttpMethod.POST, fin + "/disbursement-preparation", null,
                        Set.of(FUNDER)),
                new Endpoint("settle", HttpMethod.POST, fin + "/settlement", null, Set.of(FUNDER)),
                new Endpoint("list failed messages", HttpMethod.GET, "/api/scf/ops/outbox", null, Set.of(OPERATOR)),
                new Endpoint("get failed message", HttpMethod.GET, "/api/scf/ops/outbox/4", null, Set.of(OPERATOR)),
                new Endpoint("replay message", HttpMethod.POST, "/api/scf/ops/outbox/4/replay", null,
                        Set.of(OPERATOR)),
                new Endpoint("discard message", HttpMethod.POST, "/api/scf/ops/outbox/4/discard",
                        "{\"reason\":\"entered twice\"}", Set.of(OPERATOR)));
    }

    static Stream<Object[]> matrix() {
        List<Object[]> cases = new ArrayList<>();
        for (Endpoint endpoint : endpoints()) {
            for (String caller : CALLERS) {
                cases.add(new Object[] {endpoint, caller});
            }
        }
        return cases.stream();
    }

    @BeforeEach
    void records() {
        var order = new PurchaseOrder();
        order.setId(1L);
        order.setOrderNo("PO-1");
        order.setBuyerId("B1");
        order.setSupplierId("S1");
        order.setQuantity(10);
        order.setUnitPrice(BigDecimal.TEN);
        order.setPaymentTermDays(30);
        order.setStatus(OrderStatus.PLACED);
        order.setVersion(0);
        when(orders.find(1L)).thenReturn(order);

        var receivable = new Receivable();
        receivable.setId(2L);
        receivable.setOrderId(1L);
        receivable.setDebtorId("B1");
        receivable.setCreditorId("S1");
        receivable.setStatus(ReceivableStatus.CREATED);
        receivable.setVersion(0);
        when(receivables.find(2L)).thenReturn(receivable);
        when(financings.find(anyLong(), anyLong())).thenThrow(new BusinessException(ScfErrorCode.FINANCING_NOT_FOUND));

        var reached = new BusinessException(ScfErrorCode.ILLEGAL_TRANSITION);
        when(orders.place(anyString(), any())).thenThrow(reached);
        when(orders.ship(anyString(), anyLong())).thenThrow(reached);
        when(orders.receive(anyString(), anyLong(), anyInt())).thenThrow(reached);
        when(orders.cancel(anyString(), anyLong())).thenThrow(reached);
        when(receivables.confirm(anyString(), anyLong())).thenThrow(reached);
        when(receivables.cancel(anyString(), anyLong())).thenThrow(reached);
        when(financings.apply(anyString(), anyLong(), anyString(), any())).thenThrow(reached);
        when(financings.approve(anyString(), anyLong(), anyLong())).thenThrow(reached);
        when(financings.reject(anyString(), anyLong(), anyLong())).thenThrow(reached);
        when(financings.prepareDisbursement(anyString(), anyLong(), anyLong())).thenThrow(reached);
        when(financings.settle(anyString(), anyLong(), anyLong())).thenThrow(reached);
        when(outbox.find(anyLong())).thenThrow(reached);
        when(outbox.replay(anyLong(), anyString())).thenThrow(reached);
        when(outbox.discard(anyLong(), anyString(), anyString())).thenThrow(reached);
    }

    @ParameterizedTest(name = "{0} by {1}")
    @MethodSource("matrix")
    void onlyTheRightCallerGetsPastTheDoor(Endpoint endpoint, String caller) throws Exception {
        String[] parts = caller.split(":", -1);
        int status = mvc.perform(call(endpoint).header("X-Caller-Id", parts[0]).header("X-Caller-Roles", parts[1]))
                .andReturn().getResponse().getStatus();

        if (endpoint.allowed().contains(caller)) {
            assertThat(status).as("%s by %s", endpoint, caller).isNotIn(401, 403);
        } else {
            assertThat(status).as("%s by %s", endpoint, caller).isEqualTo(403);
            assertNoCommandRan();
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("endpoints")
    void noCallerIdIs401AndNothingRuns(Endpoint endpoint) throws Exception {
        for (String bad : new String[] {null, "", "evil\tcaller", "x".repeat(65)}) {
            var request = call(endpoint).header("X-Caller-Roles", "BUYER,SUPPLIER,FUNDER");
            if (bad != null) {
                request.header("X-Caller-Id", bad);
            }
            var response = mvc.perform(request).andReturn().getResponse();
            assertThat(response.getStatus()).as("%s with caller id %s", endpoint, bad).isEqualTo(401);
            assertThat(response.getContentAsString()).contains("COMMON.UNAUTHORIZED");
        }
        assertNoCommandRan();
    }

    @Test
    void aBuyerCannotPlaceAnOrderInAnotherBuyersName() throws Exception {
        var place = endpoints().getFirst();
        int status = mvc.perform(request(HttpMethod.POST, "/api/scf/orders").contentType("application/json")
                        .content(orderBody("B2")).header("Idempotency-Key", "k").header("X-Caller-Id", "B1")
                        .header("X-Caller-Roles", "BUYER"))
                .andReturn().getResponse().getStatus();
        assertThat(place.allowed()).containsExactly(BUYER);
        assertThat(status).isEqualTo(403);
        assertNoCommandRan();
    }

    @Test
    void aPartyIdWithAColonCanActOnItsOwnRecords() throws Exception {
        var order = orders.find(1L);
        order.setBuyerId("BUYER:001");
        int status = mvc.perform(request(HttpMethod.POST, "/api/scf/orders/1/receipt").contentType("application/json")
                        .content("{\"receivedQuantity\":1}").header("Idempotency-Key", "k")
                        .header("X-Caller-Id", "BUYER:001").header("X-Caller-Roles", "BUYER"))
                .andReturn().getResponse().getStatus();
        assertThat(status).isEqualTo(409); // reached the service (mocked to answer 409)
    }

    @Test
    void unknownRolesAreIgnoredNotTrusted() throws Exception {
        int status = mvc.perform(request(HttpMethod.POST, "/api/scf/receivables/2/financings/3/approval")
                        .header("Idempotency-Key", "k").header("X-Caller-Id", "F1")
                        .header("X-Caller-Roles", "ADMIN, funder ,ROOT"))
                .andReturn().getResponse().getStatus();
        assertThat(status).isEqualTo(403);
    }

    @Test
    void discardNeedsAReason() throws Exception {
        for (String body : new String[] {"{}", "{\"reason\":\" \"}", "{\"reason\":\"" + "x".repeat(201) + "\"}"}) {
            int status = mvc.perform(request(HttpMethod.POST, "/api/scf/ops/outbox/4/discard")
                            .contentType("application/json").content(body)
                            .header("X-Caller-Id", "O1").header("X-Caller-Roles", "OPERATOR"))
                    .andReturn().getResponse().getStatus();
            assertThat(status).isEqualTo(400);
        }
        verifyNoInteractions(outbox);
    }

    private static MockHttpServletRequestBuilder call(Endpoint endpoint) {
        var request = request(endpoint.method(), endpoint.path()).header("Idempotency-Key", "req-1");
        if (endpoint.body() != null) {
            request.contentType("application/json").content(endpoint.body());
        }
        return request;
    }

    private void assertNoCommandRan() {
        for (Object service : List.of(orders, receivables, financings)) {
            assertThat(mockingDetails(service).getInvocations())
                    .allSatisfy(call -> assertThat(READ_ONLY).contains(call.getMethod().getName()));
        }
        verifyNoInteractions(outbox);
    }

    private static String orderBody(String buyerId) {
        return """
                {"buyerId":"%s","supplierId":"S1","sku":"SKU-1","quantity":1,"unitPrice":1.00}""".formatted(buyerId);
    }
}
