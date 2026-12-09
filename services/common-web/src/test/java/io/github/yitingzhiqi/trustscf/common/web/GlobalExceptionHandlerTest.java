package io.github.yitingzhiqi.trustscf.common.web;

import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.core.error.ErrorCode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

class GlobalExceptionHandlerTest {

    enum TestErrorCode implements ErrorCode {
        THING_LOCKED;

        @Override
        public String code() {
            return "TEST." + name();
        }

        @Override
        public int httpStatus() {
            return 423;
        }

        @Override
        public String defaultMessage() {
            return "Thing is locked";
        }
    }

    record CreateThing(@NotBlank String name) {
    }

    @RestController
    static class ThingController {

        @GetMapping("/business")
        String business() {
            throw new BusinessException(TestErrorCode.THING_LOCKED);
        }

        @GetMapping("/boom")
        String boom() {
            throw new IllegalStateException("db password=hunter2 leaked in message");
        }

        @GetMapping("/things/{id}")
        String find(@org.springframework.web.bind.annotation.PathVariable long id) {
            return Long.toString(id);
        }

        @PostMapping("/things")
        String create(@Valid @RequestBody CreateThing body) {
            return body.name();
        }
    }

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new ThingController())
            .setControllerAdvice(new GlobalExceptionHandler())
            .addFilters(new RequestIdFilter())
            .build();

    @Test
    void businessExceptionKeepsItsCodeStatusAndMessage() throws Exception {
        mvc.perform(get("/business").header(RequestIdFilter.HEADER, "req-123"))
                .andExpect(status().is(423))
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("TEST.THING_LOCKED"))
                .andExpect(jsonPath("$.type").value("urn:trustscf:error:TEST.THING_LOCKED"))
                .andExpect(jsonPath("$.detail").value("Thing is locked"))
                .andExpect(jsonPath("$.instance").value("/business"))
                .andExpect(jsonPath("$.requestId").value("req-123"))
                .andExpect(header().string(RequestIdFilter.HEADER, "req-123"));
    }

    @Test
    void validationErrorsListTheFields() throws Exception {
        mvc.perform(post("/things").contentType(MediaType.APPLICATION_JSON).content("{\"name\":\" \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("COMMON.VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors[0].field").value("name"));
    }

    @Test
    void malformedJsonDoesNotEchoTheBody() throws Exception {
        mvc.perform(post("/things").contentType(MediaType.APPLICATION_JSON).content("{\"name\": secret-value"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("COMMON.BAD_REQUEST"))
                .andExpect(content().string(not(containsString("secret-value"))));
    }

    @Test
    void malformedOrOverflowingPathArgumentIsABadRequest() throws Exception {
        for (var id : new String[] {"not-a-number", "99999999999999999999"}) {
            mvc.perform(get("/things/" + id))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("COMMON.BAD_REQUEST"))
                    .andExpect(jsonPath("$.errors[0].field").value("id"));
        }
    }

    @Test
    void unexpectedExceptionHidesItsMessage() throws Exception {
        mvc.perform(get("/boom"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("COMMON.INTERNAL_ERROR"))
                .andExpect(content().string(not(containsString("hunter2"))));
    }

    @Test
    void springMvcErrorsKeepTheirStatus() throws Exception {
        mvc.perform(post("/business"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(header().string("Allow", containsString("GET")))
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("COMMON.METHOD_NOT_ALLOWED"));
        mvc.perform(post("/things").contentType(MediaType.TEXT_PLAIN).content("x"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(header().exists("Accept"))
                .andExpect(jsonPath("$.code").value("COMMON.BAD_REQUEST"));
    }

    @Test
    void generatesRequestIdWhenMissingOrUnsafe() throws Exception {
        var uuid = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
        mvc.perform(get("/business"))
                .andExpect(header().string(RequestIdFilter.HEADER, matchesPattern(uuid)));
        mvc.perform(get("/business").header(RequestIdFilter.HEADER, "evil\nINFO forged log line"))
                .andExpect(header().string(RequestIdFilter.HEADER, matchesPattern(uuid)))
                .andExpect(jsonPath("$.requestId").value(matchesPattern(uuid)));
    }
}
