package io.github.yitingzhiqi.trustscf.common.idempotency;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.common.core.error.CommonErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.regex.Pattern;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Applies {@link Idempotent} to Spring MVC handlers. Before the handler: claim
 * {@code scope:Idempotency-Key} in the {@link IdempotencyGuard}; a duplicate is rejected with
 * 409 without running the handler. After it: a 2xx response marks the key DONE, anything else
 * releases it so that the client can retry with the same key.
 */
public class IdempotencyInterceptor implements HandlerInterceptor {

    public static final String HEADER = "Idempotency-Key";
    private static final Pattern VALID_KEY = Pattern.compile("[\\x21-\\x7E]{1,128}");
    private static final String ATTEMPT = IdempotencyInterceptor.class.getName() + ".attempt";

    private record Held(String key, String token, Duration doneTtl) {
    }

    private final IdempotencyGuard guard;

    public IdempotencyInterceptor(IdempotencyGuard guard) {
        this.guard = guard;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!(handler instanceof HandlerMethod method)) {
            return true;
        }
        var idempotent = method.getMethodAnnotation(Idempotent.class);
        if (idempotent == null) {
            return true;
        }
        var clientKey = request.getHeader(HEADER);
        if (clientKey == null || !VALID_KEY.matcher(clientKey).matches()) {
            throw new BusinessException(CommonErrorCode.IDEMPOTENCY_KEY_MISSING);
        }
        var key = idempotent.scope() + ":" + clientKey;
        var attempt = guard.begin(key, Duration.ofSeconds(idempotent.processingTtlSeconds()));
        switch (attempt.claim()) {
            case DONE -> throw new BusinessException(CommonErrorCode.DUPLICATE_REQUEST);
            case IN_PROGRESS -> throw new BusinessException(CommonErrorCode.REQUEST_IN_PROGRESS);
            case ACQUIRED -> request.setAttribute(ATTEMPT,
                    new Held(key, attempt.token(), Duration.ofSeconds(idempotent.doneTtlSeconds())));
        }
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler,
            Exception ex) {
        if (!(request.getAttribute(ATTEMPT) instanceof Held held)) {
            return;
        }
        request.removeAttribute(ATTEMPT);
        int status = response.getStatus();
        if (ex == null && status >= 200 && status < 300) {
            guard.complete(held.key(), held.token(), held.doneTtl());
        } else {
            guard.abort(held.key(), held.token());
        }
    }
}
