package io.github.yitingzhiqi.trustscf.riskagent.review;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yitingzhiqi.trustscf.riskagent.tool.IotTools;
import io.github.yitingzhiqi.trustscf.riskagent.tool.KnowledgeTools;
import io.github.yitingzhiqi.trustscf.riskagent.tool.ReconcileTools;
import io.github.yitingzhiqi.trustscf.riskagent.tool.ScfCoreTools;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The model's tools must not be able to reach the code that changes things (T303, ADR-0008): no tool class
 * holds the decision client, the proposal store or the review service, by field or constructor.
 */
class ToolIsolationTest {

    static final List<Class<?>> WRITE_SIDE = List.of(ScfDecisionClient.class, ProposalStore.class,
            FinancingReviewService.class);

    @Test
    void noToolDependsOnTheWriteSide() {
        for (Class<?> tool : List.of(ScfCoreTools.class, IotTools.class, ReconcileTools.class, KnowledgeTools.class)) {
            Stream<Class<?>> types = Stream.concat(
                    Arrays.stream(tool.getDeclaredConstructors()).map(Constructor::getParameterTypes).flatMap(Arrays::stream),
                    Arrays.stream(tool.getDeclaredFields()).map(Field::getType));
            assertThat(types.toList()).as(tool.getSimpleName()).doesNotContainAnyElementsOf(WRITE_SIDE);
        }
    }
}
