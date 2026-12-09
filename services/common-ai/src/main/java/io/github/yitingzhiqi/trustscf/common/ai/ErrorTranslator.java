package io.github.yitingzhiqi.trustscf.common.ai;

import com.anthropic.errors.AnthropicInvalidDataException;
import com.anthropic.errors.AnthropicIoException;
import com.anthropic.errors.AnthropicServiceException;
import com.openai.errors.OpenAIInvalidDataException;
import com.openai.errors.OpenAIIoException;
import com.openai.errors.OpenAIServiceException;
import java.io.IOException;
import io.github.yitingzhiqi.trustscf.common.ai.ModelClientException.Kind;

/**
 * Maps whatever the vendor SDK (possibly wrapped by Spring AI) threw to a {@link ModelClientException}.
 * Only the exception type and HTTP status are used: the vendor's error body can echo the request, so
 * it is not copied into the message.
 */
final class ErrorTranslator {

    private ErrorTranslator() {
    }

    static ModelClientException translate(ModelProvider provider, RuntimeException failure) {
        if (failure instanceof ModelClientException mce) {
            return mce;
        }
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof OpenAIServiceException e) {
                return byStatus(provider, e.statusCode(), t, failure);
            }
            if (t instanceof AnthropicServiceException e) {
                return byStatus(provider, e.statusCode(), t, failure);
            }
            if (t instanceof OpenAIIoException || t instanceof AnthropicIoException || t instanceof IOException) {
                return new ModelClientException(Kind.UNAVAILABLE, provider, 0,
                        "network failure or timeout (" + t.getClass().getSimpleName() + ")", failure);
            }
            if (t instanceof OpenAIInvalidDataException || t instanceof AnthropicInvalidDataException) {
                return new ModelClientException(Kind.INVALID_RESPONSE, provider, 0,
                        "unreadable response (" + t.getClass().getSimpleName() + ")", failure);
            }
        }
        return new ModelClientException(Kind.INVALID_RESPONSE, provider, 0,
                "unexpected failure (" + failure.getClass().getSimpleName() + ")", failure);
    }

    private static ModelClientException byStatus(ModelProvider provider, int status, Throwable source,
            RuntimeException failure) {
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
        return new ModelClientException(kind, provider, status, source.getClass().getSimpleName(), failure);
    }
}
