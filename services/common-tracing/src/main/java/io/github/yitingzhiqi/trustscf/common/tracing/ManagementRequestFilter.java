package io.github.yitingzhiqi.trustscf.common.tracing;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.exporter.FinishedSpan;
import io.micrometer.tracing.exporter.SpanExportingPredicate;

/** Rejects server spans of actuator endpoints and of the probe paths common-web adds (ADR-005). */
final class ManagementRequestFilter implements SpanExportingPredicate {

    /** Set by Spring's servlet and reactive server observations: the path of the request. */
    static final String PATH_TAG = "http.url";

    @Override
    public boolean isExportable(FinishedSpan span) {
        if (span.getKind() != Span.Kind.SERVER) {
            return true;
        }
        String path = span.getTags().get(PATH_TAG);
        return path == null || !(path.equals("/livez") || path.equals("/readyz")
                || path.equals("/actuator") || path.startsWith("/actuator/"));
    }
}
