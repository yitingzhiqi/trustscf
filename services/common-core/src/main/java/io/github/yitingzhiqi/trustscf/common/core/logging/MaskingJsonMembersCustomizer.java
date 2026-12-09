package io.github.yitingzhiqi.trustscf.common.core.logging;

import org.springframework.boot.json.JsonWriter;
import org.springframework.boot.logging.structured.StructuredLoggingJsonMembersCustomizer;

/**
 * Masks every string written to a structured (JSON) log line: values under a sensitive key are
 * hidden completely, and free text such as the message is scanned by {@link SensitiveDataMasker}.
 *
 * <p>Registered by {@code logging.structured.json.customizer}, set in the common defaults.
 */
public class MaskingJsonMembersCustomizer implements StructuredLoggingJsonMembersCustomizer<Object> {

    @Override
    public void customize(JsonWriter.Members<Object> members) {
        members.applyingValueProcessor(new MaskingValueProcessor());
    }

    /**
     * Typed on {@code Object} and checking for strings itself: a processor typed on
     * {@code String} was silently skipped by Spring Boot 4.0.10 (see MaskingJsonMembersCustomizerTest).
     */
    static final class MaskingValueProcessor implements JsonWriter.ValueProcessor<Object> {

        @Override
        public Object processValue(JsonWriter.MemberPath path, Object value) {
            if (!(value instanceof CharSequence text)) {
                return value;
            }
            if (path != null && SensitiveDataMasker.isSensitiveKey(path.name())) {
                return SensitiveDataMasker.MASK;
            }
            return SensitiveDataMasker.maskText(text.toString());
        }
    }
}
