package io.github.yitingzhiqi.trustscf.common.ai;

import com.anthropic.errors.AnthropicInvalidDataException;
import com.anthropic.errors.AnthropicIoException;
import com.anthropic.errors.AnthropicServiceException;
import com.openai.errors.OpenAIInvalidDataException;
import com.openai.errors.OpenAIIoException;
import com.openai.errors.OpenAIServiceException;
import com.openai.errors.SseException;
import java.io.IOException;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClientException.Kind;

/**
 * Maps whatever the vendor SDK (possibly wrapped by Spring AI) threw to a {@link ModelClientException}.
 * Only the exception type and HTTP status are used: the vendor's error body can echo the request, so
 * it is not copied into the message. The original exception is not kept as the cause either (its
 * message carries that body, and handlers log the whole chain); a {@link #scrub scrubbed} copy keeps
 * the class names and stack traces for debugging without any message text.
 */
final class ErrorTranslator {

    private ErrorTranslator() {
    }

    static ModelClientException translate(ModelProvider provider, RuntimeException failure) {
        if (failure instanceof ModelClientException mce) {
            return mce;
        }
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof SseException || t instanceof com.anthropic.errors.SseException) {
                // An error event inside a stream that began with HTTP 200.
                return new ModelClientException(Kind.UNAVAILABLE, provider, 0, "stream failed", scrub(failure));
            }
            if (t instanceof OpenAIServiceException e) {
                return byStatus(provider, e.statusCode(), t, scrub(failure));
            }
            if (t instanceof AnthropicServiceException e) {
                return byStatus(provider, e.statusCode(), t, scrub(failure));
            }
            if (t instanceof OpenAIIoException || t instanceof AnthropicIoException || t instanceof IOException) {
                return new ModelClientException(Kind.UNAVAILABLE, provider, 0,
                        "network failure or timeout (" + t.getClass().getSimpleName() + ")", scrub(failure));
            }
            if (t instanceof OpenAIInvalidDataException || t instanceof AnthropicInvalidDataException) {
                return new ModelClientException(Kind.INVALID_RESPONSE, provider, 0,
                        "unreadable response (" + t.getClass().getSimpleName() + ")", scrub(failure));
            }
        }
        return new ModelClientException(Kind.INVALID_RESPONSE, provider, 0,
                "unexpected failure (" + failure.getClass().getSimpleName() + ")", scrub(failure));
    }

    /** Max depth of the scrubbed cause chain; guards against cyclic chains. */
    private static final int MAX_CAUSES = 8;

    /**
     * A copy of the cause chain with class names and stack traces but no messages and no suppressed
     * exceptions, so nothing the vendor sent back can reach a log.
     */
    static Throwable scrub(Throwable original) {
        Throwable scrubbedHead = null;
        Throwable previous = null;
        int depth = 0;
        for (Throwable t = original; t != null && depth < MAX_CAUSES; t = t.getCause(), depth++) {
            Throwable copy = new ScrubbedCause(t.getClass().getName());
            copy.setStackTrace(t.getStackTrace());
            if (previous == null) {
                scrubbedHead = copy;
            } else {
                previous.initCause(copy);
            }
            previous = copy;
        }
        return scrubbedHead;
    }

    /** Stands in for a vendor exception: its message is only the original class name. */
    static final class ScrubbedCause extends RuntimeException {
        private static final long serialVersionUID = 1L;

        ScrubbedCause(String originalClassName) {
            super(originalClassName); // cause left unset so scrub() can chain the next copy
        }
    }

    private static ModelClientException byStatus(ModelProvider provider, int status, Throwable source,
            Throwable cause) {
        return forStatus(provider, status, source.getClass().getSimpleName(), cause);
    }

    /** Maps an HTTP status to a {@link Kind}; {@code detail} must not contain anything the vendor sent back. */
    static ModelClientException forStatus(ModelProvider provider, int status, String detail, Throwable cause) {
        Kind kind;
        if (status == 401 || status == 403) {
            kind = Kind.AUTH;
        } else if (status == 429) {
            kind = Kind.RATE_LIMITED;
        } else if (status == 408 || status >= 500) {
            kind = Kind.UNAVAILABLE; // includes Anthropic's 529 "overloaded"
        } else {
            kind = Kind.BAD_REQUEST;
        }
        return new ModelClientException(kind, provider, status, detail, cause);
    }
}
