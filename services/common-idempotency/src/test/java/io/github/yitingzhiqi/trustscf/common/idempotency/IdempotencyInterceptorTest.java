package io.github.yitingzhiqi.trustscf.common.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.yitingzhiqi.trustscf.common.web.GlobalExceptionHandler;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

class IdempotencyInterceptorTest {

    @RestController
    static class PaymentController {

        final AtomicInteger calls = new AtomicInteger();

        @Idempotent(scope = "test.pay", doneTtlSeconds = 60)
        @PostMapping("/pay")
        @ResponseStatus(HttpStatus.CREATED)
        String pay(@RequestParam(defaultValue = "false") boolean fail) {
            calls.incrementAndGet();
            if (fail) {
                throw new IllegalStateException("bank timeout");
            }
            return "paid";
        }

        @GetMapping("/status")
        String status() {
            calls.incrementAndGet();
            return "ok";
        }
    }

    private final MutableClock clock = new MutableClock();
    private final PaymentController controller = new PaymentController();
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
            .setControllerAdvice(new GlobalExceptionHandler())
            .addInterceptors(new IdempotencyInterceptor(
                    new IdempotencyGuard(new InMemoryIdempotencyStore(clock), "idem:test:")))
            .build();

    @Test
    void firstRequestRunsDuplicateIsRejectedWithoutRunning() throws Exception {
        mvc.perform(post("/pay").header(IdempotencyInterceptor.HEADER, "k-1")).andExpect(status().isCreated());
        mvc.perform(post("/pay").header(IdempotencyInterceptor.HEADER, "k-1"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("COMMON.DUPLICATE_REQUEST"));

        assertThat(controller.calls).hasValue(1);
    }

    @Test
    void differentKeysAreIndependent() throws Exception {
        mvc.perform(post("/pay").header(IdempotencyInterceptor.HEADER, "k-a")).andExpect(status().isCreated());
        mvc.perform(post("/pay").header(IdempotencyInterceptor.HEADER, "k-b")).andExpect(status().isCreated());

        assertThat(controller.calls).hasValue(2);
    }

    @Test
    void missingOrInvalidKeyIsRejected() throws Exception {
        mvc.perform(post("/pay"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("COMMON.IDEMPOTENCY_KEY_MISSING"));
        mvc.perform(post("/pay").header(IdempotencyInterceptor.HEADER, "has space"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/pay").header(IdempotencyInterceptor.HEADER, "x".repeat(129)))
                .andExpect(status().isBadRequest());

        assertThat(controller.calls).hasValue(0);
    }

    @Test
    void failedRequestReleasesTheKeyForARetry() throws Exception {
        mvc.perform(post("/pay").param("fail", "true").header(IdempotencyInterceptor.HEADER, "k-2"))
                .andExpect(status().isInternalServerError());
        mvc.perform(post("/pay").header(IdempotencyInterceptor.HEADER, "k-2")).andExpect(status().isCreated());

        assertThat(controller.calls).hasValue(2);
    }

    @Test
    void keyIsAcceptedAgainAfterTheDoneTtl() throws Exception {
        mvc.perform(post("/pay").header(IdempotencyInterceptor.HEADER, "k-3")).andExpect(status().isCreated());

        clock.advance(Duration.ofSeconds(61));

        mvc.perform(post("/pay").header(IdempotencyInterceptor.HEADER, "k-3")).andExpect(status().isCreated());
    }

    @Test
    void methodsWithoutTheAnnotationNeedNoKey() throws Exception {
        mvc.perform(get("/status")).andExpect(status().isOk());
        mvc.perform(get("/status")).andExpect(status().isOk());

        assertThat(controller.calls).hasValue(2);
    }
}
