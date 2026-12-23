package io.github.yitingzhiqi.trustscf.knowledge.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.yitingzhiqi.trustscf.common.web.GlobalExceptionHandler;
import io.github.yitingzhiqi.trustscf.knowledge.answer.AnswerResult;
import io.github.yitingzhiqi.trustscf.knowledge.answer.AnswerService;
import io.github.yitingzhiqi.trustscf.knowledge.answer.AnswerUnavailableException;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentType;
import io.github.yitingzhiqi.trustscf.knowledge.search.SearchFilter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.OngoingStubbing;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The event stream's shape and how failures are reported before and after it starts (T622). */
class AnswerControllerTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final AnswerResult RESULT = new AnswerResult(true, "单价\n8600 元[1]", null, List.of(), List.of(),
            true, List.of());

    private final AnswerService answers = mock(AnswerService.class);
    private final AnswerController controller = new AnswerController(answers, JSON);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
            .setControllerAdvice(new GlobalExceptionHandler()).build();

    private record Event(String name, JsonNode data) {
    }

    private OngoingStubbing<AnswerResult> asked() {
        return when(answers.answer(any(), any(), any()));
    }

    private MockHttpServletResponse ask() throws Exception {
        return mvc.perform(post("/api/knowledge/answer/stream").contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\":\"单价？\",\"docType\":\"CONTRACT\"}")).andReturn().getResponse();
    }

    private static List<Event> events(MockHttpServletResponse response) {
        String body = new String(response.getContentAsByteArray(), StandardCharsets.UTF_8);
        assertThat(body).endsWith("\n\n");
        List<Event> events = new ArrayList<>();
        for (String block : body.split("\n\n")) {
            String[] lines = block.split("\n");
            assertThat(lines).hasSize(2);
            events.add(new Event(lines[0].substring("event: ".length()),
                    JSON.readTree(lines[1].substring("data: ".length()))));
        }
        return events;
    }

    @Test
    void piecesAreFollowedByTheWholeResult() throws Exception {
        when(answers.answer(eq("单价？"), eq(new SearchFilter(DocumentType.CONTRACT, null)), any()))
                .thenAnswer(call -> {
                    Consumer<String> onText = call.getArgument(2);
                    onText.accept("单价\n");
                    onText.accept("8600 元[1]");
                    return RESULT;
                });

        MockHttpServletResponse response = ask();

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentType()).startsWith("text/event-stream");
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-cache");
        assertThat(response.getHeader("X-Accel-Buffering")).isEqualTo("no");
        List<Event> events = events(response);
        assertThat(events).extracting(Event::name).containsExactly("delta", "delta", "result");
        assertThat(events.get(0).data().path("text").asString()).isEqualTo("单价\n");
        assertThat(events.get(2).data()).isEqualTo(JSON.readTree(JSON.writeValueAsString(RESULT)));
    }

    @Test
    void failuresBeforeTheFirstEventAreOrdinaryHttpErrors() throws Exception {
        asked().thenThrow(new IllegalArgumentException("question must not be blank"));
        mvc.perform(post("/api/knowledge/answer/stream").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(header().doesNotExist("X-Accel-Buffering"))
                .andExpect(jsonPath("$.code").value("COMMON.VALIDATION_FAILED"));

        org.mockito.Mockito.reset(answers);
        asked().thenThrow(new AnswerUnavailableException("chat model failed: UNAVAILABLE", null));
        MockHttpServletResponse response = ask();
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getContentAsString()).contains("ANSWER_UNAVAILABLE");
    }

    @Test
    void failuresAfterTheFirstEventAreTheLastEvent() throws Exception {
        asked().thenAnswer(call -> {
            call.<Consumer<String>>getArgument(2).accept("单价[1]");
            throw new AnswerUnavailableException("chat model failed: UNAVAILABLE", null);
        });
        List<Event> events = events(ask());
        assertThat(events).extracting(Event::name).containsExactly("delta", "error");
        assertThat(events.get(1).data().path("status").asInt()).isEqualTo(503);
        assertThat(events.get(1).data().path("code").asString()).isEqualTo("KNOWLEDGE.ANSWER_UNAVAILABLE");
        assertThat(events.get(1).data().path("title").asString()).isEqualTo("Service Unavailable");
        assertThat(events.get(1).data().has("requestId")).isTrue();
    }

    @Test
    void anUnexpectedFailureDoesNotTellItsMessage() throws Exception {
        asked().thenAnswer(call -> {
            call.<Consumer<String>>getArgument(2).accept("单价[1]");
            throw new IllegalStateException("jdbc:mysql://internal");
        });
        MockHttpServletResponse response = ask();
        assertThat(events(response).get(1).data().path("status").asInt()).isEqualTo(500);
        assertThat(response.getContentAsString()).doesNotContain("jdbc");
    }

    @Test
    void aClosedConnectionEndsTheAnswerQuietly() {
        List<String> written = new ArrayList<>();
        asked().thenAnswer(call -> {
            Consumer<String> onText = call.getArgument(2);
            onText.accept("单价");
            written.add("the model went on");
            return RESULT;
        });
        controller.stream(new AnswerController.AnswerBody("q", null, null), new MockHttpServletRequest(),
                new ClosedResponse());
        assertThat(written).isEmpty();
    }

    /** A response whose connection is gone. */
    private static final class ClosedResponse extends jakarta.servlet.http.HttpServletResponseWrapper {

        ClosedResponse() {
            super(new MockHttpServletResponse());
        }

        @Override
        public void flushBuffer() throws IOException {
            throw new IOException("Broken pipe");
        }
    }
}
