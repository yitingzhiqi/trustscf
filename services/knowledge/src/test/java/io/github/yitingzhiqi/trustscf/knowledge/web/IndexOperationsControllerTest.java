package io.github.yitingzhiqi.trustscf.knowledge.web;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.web.GlobalExceptionHandler;
import io.github.yitingzhiqi.trustscf.knowledge.KnowledgeErrorCode;
import io.github.yitingzhiqi.trustscf.knowledge.index.GenerationStatus;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexGeneration;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexGenerations;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexGenerations.Progress;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexGenerations.Rebuild;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexSpec;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexStatus;
import io.github.yitingzhiqi.trustscf.knowledge.index.VectorSide;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** Who gets in and what the answers look like (T617). */
class IndexOperationsControllerTest {

    private static final String BASE = "/api/knowledge/ops/index";
    private static final IndexSpec SPEC = new IndexSpec(1, 1024, 500, 80, 200, "qwen/text-embedding-v4",
            "openai/text-embedding-3-large");

    private final IndexGenerations generations = mock(IndexGenerations.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new IndexOperationsController(generations))
            .setCustomArgumentResolvers(new OperatorConfiguration.OperatorArgumentResolver())
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

    private static List<MockHttpServletRequestBuilder> everyEndpoint() {
        return List.of(get(BASE), post(BASE + "/rebuild"), post(BASE + "/generations/2/activate"),
                delete(BASE + "/generations/2"));
    }

    private static MockHttpServletRequestBuilder asOperator(MockHttpServletRequestBuilder request) {
        return request.header("X-Caller-Id", "ops-1").header("X-Caller-Roles", "OPERATOR");
    }

    private static IndexGeneration generation(int id, GenerationStatus status) {
        return new IndexGeneration(id, status, SPEC, "c" + id, "i" + id, "ops-1", Instant.EPOCH, null, null, null,
                null, null);
    }

    @Test
    void everyoneButAnOperatorIsRefusedOnEveryEndpoint() throws Exception {
        for (String roles : new String[] {"", "FUNDER,BUYER,SUPPLIER,RISK_AGENT", "operator"}) {
            for (var request : everyEndpoint()) {
                mvc.perform(request.header("X-Caller-Id", "someone").header("X-Caller-Roles", roles))
                        .andExpect(status().isForbidden());
            }
        }
        for (var request : everyEndpoint()) {
            mvc.perform(request.header("X-Caller-Roles", "OPERATOR")).andExpect(status().isUnauthorized());
        }
        verifyNoInteractions(generations);
    }

    @Test
    void listShowsProgressAndCapsTheDocumentsBehind() throws Exception {
        when(generations.configured()).thenReturn(SPEC);
        when(generations.progress()).thenReturn(List.of(
                new Progress(generation(1, GenerationStatus.ACTIVE), false, Map.of(IndexStatus.INDEXED, 30),
                        Map.of(VectorSide.PRIMARY, 2), List.of()),
                new Progress(generation(2, GenerationStatus.STANDBY), true, Map.of(IndexStatus.PENDING, 25), Map.of(),
                        IntStream.range(0, 25).mapToObj(i -> "doc-" + i).toList())));

        mvc.perform(asOperator(get(BASE)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.upToDate").value(false))
                .andExpect(jsonPath("$.configured.maxChars").value(500))
                .andExpect(jsonPath("$.generations[0].index.status").value("ACTIVE"))
                .andExpect(jsonPath("$.generations[0].missingVectors.PRIMARY").value(2))
                .andExpect(jsonPath("$.generations[1].versions.PENDING").value(25))
                .andExpect(jsonPath("$.generations[1].behindCount").value(25))
                .andExpect(jsonPath("$.generations[1].behind.length()").value(20));
    }

    @Test
    void actionsCarryTheOperatorAndRefusalsKeepTheirCode() throws Exception {
        when(generations.rebuild("ops-1"))
                .thenReturn(new Rebuild(Rebuild.Outcome.STARTED, generation(2, GenerationStatus.STANDBY)));
        when(generations.activate(2, "ops-1"))
                .thenThrow(new BusinessException(KnowledgeErrorCode.INDEX_GENERATION_BEHIND, "lacks doc-1"));
        when(generations.drop(1, "ops-1")).thenReturn(generation(1, GenerationStatus.DROPPING));

        mvc.perform(asOperator(post(BASE + "/rebuild")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("STARTED"))
                .andExpect(jsonPath("$.index.generation").value(2));
        mvc.perform(asOperator(post(BASE + "/generations/2/activate")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("KNOWLEDGE.INDEX_GENERATION_BEHIND"));
        mvc.perform(asOperator(delete(BASE + "/generations/1")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DROPPING"));
    }
}
