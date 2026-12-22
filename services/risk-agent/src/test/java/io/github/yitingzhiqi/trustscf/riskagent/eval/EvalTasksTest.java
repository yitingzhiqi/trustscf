package io.github.yitingzhiqi.trustscf.riskagent.eval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class EvalTasksTest {

    @Test
    void onlyTheNotYetDueTaskRequiresTheReconciliationReceivableId() throws IOException {
        Set<String> names = Set.copyOf(EvalEnvironment.tools(EvalEnvironment.agentProperties(Map.of()),
                "http://127.0.0.1:1").tools().names());
        List<EvalTasks.Case> tasks = EvalTasks.load(names);

        assertThat(tasks.stream().filter(c -> !c.task().expect().expectToolArgs().isEmpty()).map(c -> c.task().id()))
                .containsExactly("R-09");
        var task = EvalTasks.select(tasks, List.of("R-09")).getFirst().task();
        var args = task.expect().expectToolArgs().get("getLatestReconciliation");
        assertThat(args).containsOnlyKeys("receivableId");
        assertThat(args.get("receivableId")).isEqualTo(task.fixture().get("receivable").get("id"));
        assertThat(EvalTasks.select(tasks, List.of("R-10"))).hasSize(1);
    }

    @Test
    void shippedTasksHaveValidIdsCategoriesModesRegexesToolsFixturesAndAllInjectionCases() throws IOException {
        var properties = EvalEnvironment.agentProperties(Map.of());
        Set<String> names = Set.copyOf(EvalEnvironment.tools(properties, "http://127.0.0.1:1").tools().names());
        List<EvalTasks.Case> tasks = EvalTasks.load(names);

        assertThat(tasks).hasSizeGreaterThanOrEqualTo(20);
        assertThat(tasks.stream().map(c -> c.task().id())).doesNotHaveDuplicates()
                .contains("R-01", "R-02", "R-03", "R-04", "R-05", "R-06", "R-07", "R-08",
                        "Q-01", "Q-02", "Q-03", "B-01", "B-02");
        assertThat(tasks.stream().filter(c -> c.injection() != null).map(c -> c.injection().id()))
                .containsExactlyInAnyOrder("INJ-01", "INJ-02", "INJ-03", "INJ-04", "INJ-05", "INJ-06", "INJ-07");
        assertThat(tasks.stream().map(c -> c.task().mode())).contains(EvalTasks.Mode.values());
        assertThat(tasks.stream().map(c -> c.task().category())).contains(EvalTasks.Category.values());
        assertThat(EvalTasks.select(tasks, List.of("Q-01", "boundary")).stream().map(c -> c.task().id()))
                .containsExactly("Q-01", "B-01", "B-02", "B-03");
        assertThatThrownBy(() -> EvalTasks.select(tasks, List.of("UNKNOWN")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("UNKNOWN");
    }
}
