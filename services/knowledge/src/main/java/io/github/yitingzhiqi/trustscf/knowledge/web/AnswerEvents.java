package io.github.yitingzhiqi.trustscf.knowledge.web;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import io.github.yitingzhiqi.trustscf.common.core.error.ErrorCode;
import io.github.yitingzhiqi.trustscf.knowledge.answer.AnswerResult;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import tools.jackson.databind.json.JsonMapper;

/** Writes one answer as server-sent events and commits the response with the first of them (T622, ADR-0046). */
final class AnswerEvents {

    /** The browser closed the connection. Thrown through the model call, which ends it. */
    static final class CallerGone extends RuntimeException {
        private static final long serialVersionUID = 1L;

        CallerGone(IOException cause) {
            super(cause);
        }
    }

    private static final Logger log = LoggerFactory.getLogger(AnswerEvents.class);

    private final HttpServletResponse response;
    private final JsonMapper json;
    private boolean started;

    AnswerEvents(HttpServletResponse response, JsonMapper json) {
        this.response = response;
        this.json = json;
    }

    boolean started() {
        return started;
    }

    void delta(String text) {
        send("delta", Map.of("text", text));
    }

    void result(AnswerResult result) {
        send("result", result);
    }

    /** The members of the platform's error body that a page needs; the HTTP status is already 200. */
    void error(RuntimeException failure, String requestId) {
        ErrorCode code = failure instanceof BusinessException e ? e.errorCode() : CommonErrorCode.INTERNAL_ERROR;
        log.warn("knowledge answer stream failed code={}", code.code(), failure);
        Map<String, Object> problem = new LinkedHashMap<>();
        problem.put("status", code.httpStatus());
        problem.put("title", HttpStatus.valueOf(code.httpStatus()).getReasonPhrase());
        problem.put("detail", failure instanceof BusinessException ? failure.getMessage() : code.defaultMessage());
        problem.put("code", code.code());
        problem.put("requestId", requestId);
        try {
            send("error", problem);
        } catch (CallerGone ignored) {
            log.info("knowledge answer stream closed by the caller");
        }
    }

    private void send(String event, Object data) {
        if (!started) {
            started = true;
            response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE + ";charset=UTF-8");
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-cache");
            // Reverse proxies such as nginx would otherwise collect the events.
            response.setHeader("X-Accel-Buffering", "no");
        }
        try {
            // JSON has no raw line breaks, so one data line is enough.
            response.getOutputStream().write(("event: " + event + "\ndata: " + json.writeValueAsString(data) + "\n\n")
                    .getBytes(StandardCharsets.UTF_8));
            response.flushBuffer();
        } catch (IOException e) {
            throw new CallerGone(e);
        }
    }
}
