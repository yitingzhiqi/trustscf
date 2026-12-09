package io.github.yitingzhiqi.trustscf.common.web;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import io.github.yitingzhiqi.trustscf.common.core.error.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.TypeMismatchException;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/**
 * Turns every exception into one error shape: RFC 9457 {@code application/problem+json} with
 * two extra members, {@code code} (an {@link ErrorCode}) and {@code requestId}.
 *
 * <pre>
 * {"type":"urn:trustscf:error:COMMON.VALIDATION_FAILED","title":"Bad Request","status":400,
 *  "detail":"Request validation failed","instance":"/api/demo/orders",
 *  "code":"COMMON.VALIDATION_FAILED","requestId":"...","errors":[{"field":"sku","message":"must not be blank"}]}
 * </pre>
 *
 * Unexpected exceptions are logged with their stack trace and answered with
 * {@link CommonErrorCode#INTERNAL_ERROR}; their message never reaches the client.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(BusinessException.class)
    ResponseEntity<ProblemDetail> business(BusinessException e, HttpServletRequest request) {
        var code = e.errorCode();
        if (code.httpStatus() >= 500) {
            log.warn("Business error {}: {}", code.code(), e.getMessage(), e);
        } else {
            log.info("Business error {}: {}", code.code(), e.getMessage());
        }
        return respond(code, e.getMessage(), request, null);
    }

    @ExceptionHandler(BindException.class)
    ResponseEntity<ProblemDetail> bind(BindException e, HttpServletRequest request) {
        var errors = e.getFieldErrors().stream()
                .map(f -> Map.of("field", f.getField(), "message", String.valueOf(f.getDefaultMessage())))
                .toList();
        return respond(CommonErrorCode.VALIDATION_FAILED, CommonErrorCode.VALIDATION_FAILED.defaultMessage(), request, errors);
    }

    @ExceptionHandler(HandlerMethodValidationException.class)
    ResponseEntity<ProblemDetail> methodValidation(HandlerMethodValidationException e, HttpServletRequest request) {
        var errors = e.getParameterValidationResults().stream()
                .flatMap(r -> r.getResolvableErrors().stream()
                        .map(err -> Map.of("field", String.valueOf(r.getMethodParameter().getParameterName()),
                                "message", String.valueOf(err.getDefaultMessage()))))
                .toList();
        return respond(CommonErrorCode.VALIDATION_FAILED, CommonErrorCode.VALIDATION_FAILED.defaultMessage(), request, errors);
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    ResponseEntity<ProblemDetail> missingHeader(MissingRequestHeaderException e, HttpServletRequest request) {
        return respond(CommonErrorCode.BAD_REQUEST, "Missing request header " + e.getHeaderName(), request, null);
    }

    /** A path or query argument that does not convert, e.g. {@code /orders/abc} or an overflowing number for a long. */
    @ExceptionHandler(TypeMismatchException.class)
    ResponseEntity<ProblemDetail> typeMismatch(TypeMismatchException e, HttpServletRequest request) {
        var name = e instanceof MethodArgumentTypeMismatchException m ? m.getName() : e.getPropertyName();
        return respond(CommonErrorCode.BAD_REQUEST, "Invalid value for parameter " + name, request,
                List.of(Map.of("field", String.valueOf(name), "message", "invalid value")));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ProblemDetail> unreadable(HttpMessageNotReadableException e, HttpServletRequest request) {
        // The parser message can echo the request body; keep it out of the response and logs.
        return respond(CommonErrorCode.BAD_REQUEST, "Request body is missing or not valid JSON", request, null);
    }

    /**
     * Last resort. Spring MVC's own exceptions (404 no handler, 405, 415, ...) implement
     * {@link ErrorResponse} and keep their status; everything else is an internal error.
     */
    @ExceptionHandler(Exception.class)
    ResponseEntity<ProblemDetail> unexpected(Exception e, HttpServletRequest request) {
        if (e instanceof ErrorResponse springError) {
            var status = springError.getStatusCode();
            var code = mapStatus(status);
            // Keep Spring's headers, e.g. Allow on 405 and Accept on 415.
            var response = respond(code, code.defaultMessage(), request, null, status);
            return ResponseEntity.status(status)
                    .headers(springError.getHeaders())
                    .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                    .body(response.getBody());
        }
        log.error("Unhandled exception on {} {}", request.getMethod(), request.getRequestURI(), e);
        return respond(CommonErrorCode.INTERNAL_ERROR, CommonErrorCode.INTERNAL_ERROR.defaultMessage(), request, null);
    }

    private static CommonErrorCode mapStatus(HttpStatusCode status) {
        return switch (status.value()) {
            case 401 -> CommonErrorCode.UNAUTHORIZED;
            case 403 -> CommonErrorCode.FORBIDDEN;
            case 404 -> CommonErrorCode.NOT_FOUND;
            case 405 -> CommonErrorCode.METHOD_NOT_ALLOWED;
            case 409 -> CommonErrorCode.CONFLICT;
            case 429 -> CommonErrorCode.TOO_MANY_REQUESTS;
            case 503 -> CommonErrorCode.DEPENDENCY_UNAVAILABLE;
            default -> status.is4xxClientError() ? CommonErrorCode.BAD_REQUEST : CommonErrorCode.INTERNAL_ERROR;
        };
    }

    private static ResponseEntity<ProblemDetail> respond(ErrorCode code, String detail, HttpServletRequest request,
            List<Map<String, String>> errors) {
        return respond(code, detail, request, errors, HttpStatusCode.valueOf(code.httpStatus()));
    }

    private static ResponseEntity<ProblemDetail> respond(ErrorCode code, String detail, HttpServletRequest request,
            List<Map<String, String>> errors, HttpStatusCode status) {
        var problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(URI.create("urn:trustscf:error:" + code.code()));
        var reason = HttpStatus.resolve(status.value());
        problem.setTitle(reason != null ? reason.getReasonPhrase() : "Error");
        problem.setInstance(URI.create(request.getRequestURI()));
        problem.setProperty("code", code.code());
        problem.setProperty("requestId", RequestIdFilter.current(request));
        if (errors != null && !errors.isEmpty()) {
            problem.setProperty("errors", errors);
        }
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(problem);
    }
}
