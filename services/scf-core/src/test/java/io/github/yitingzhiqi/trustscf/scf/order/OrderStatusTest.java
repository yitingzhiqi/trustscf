package io.github.yitingzhiqi.trustscf.scf.order;

import static io.github.yitingzhiqi.trustscf.scf.order.OrderStatus.CANCELLED;
import static io.github.yitingzhiqi.trustscf.scf.order.OrderStatus.PLACED;
import static io.github.yitingzhiqi.trustscf.scf.order.OrderStatus.RECEIVED;
import static io.github.yitingzhiqi.trustscf.scf.order.OrderStatus.SHIPPED;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class OrderStatusTest {

    private static final Set<List<OrderStatus>> ALLOWED = Set.of(
            List.of(PLACED, SHIPPED),
            List.of(PLACED, CANCELLED),
            List.of(SHIPPED, RECEIVED),
            List.of(SHIPPED, CANCELLED));

    static Stream<Arguments> allPairs() {
        List<Arguments> pairs = new ArrayList<>();
        for (OrderStatus from : OrderStatus.values()) {
            for (OrderStatus to : OrderStatus.values()) {
                pairs.add(Arguments.of(from, to, ALLOWED.contains(List.of(from, to))));
            }
        }
        return pairs.stream();
    }

    @ParameterizedTest(name = "{0} -> {1} allowed={2}")
    @MethodSource("allPairs")
    void transitionTable(OrderStatus from, OrderStatus to, boolean allowed) {
        assertThat(from.canTransitionTo(to)).isEqualTo(allowed);
    }
}
