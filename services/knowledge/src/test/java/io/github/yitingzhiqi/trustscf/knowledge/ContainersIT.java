package io.github.yitingzhiqi.trustscf.knowledge;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Shared set-up of the integration tests: one Spring context, so one set of throwaway MySQL, SeaweedFS, Milvus
 * and Elasticsearch for every test class, plus an in-process {@link FakeLedger} and the {@link FakeModelClient}.
 * Background work runs on short intervals so the tests wait milliseconds, not seconds.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "trustscf.knowledge.anchoring.poll-interval=200ms",
        "trustscf.knowledge.anchoring.initial-backoff=100ms",
        "trustscf.knowledge.anchoring.max-backoff=500ms",
        "trustscf.knowledge.index.env=it",
        "trustscf.knowledge.index.drop-grace=3s",
        "trustscf.knowledge.index.embedding.slice-size=3",
        "trustscf.knowledge.index.embedding.pause-after-failure=300ms",
        "trustscf.knowledge.index.dispatch.poll-interval=200ms",
        "trustscf.knowledge.index.dispatch.initial-backoff=100ms",
        "trustscf.knowledge.index.dispatch.max-backoff=500ms"})
@Import({TestContainersConfig.class, FakeModelConfig.class})
abstract class ContainersIT {

    /** Lives as long as the test JVM: every class shares the cached context that points at it. */
    static final FakeLedger LEDGER = new FakeLedger();

    @DynamicPropertySource
    static void ledger(DynamicPropertyRegistry registry) {
        registry.add("trustscf.knowledge.ledger.base-url", LEDGER::baseUrl);
    }
}
