package io.github.yitingzhiqi.trustscf.common.tracing;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.data.DelegatingSpanData;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.data.StatusData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.util.Collection;
import java.util.List;

/**
 * Last stop before a span leaves the process: the rules for logs (AGENTS.md section 7) apply to traces too.
 * <ul>
 *   <li>Exception messages and stack traces are dropped, the exception type stays. A message may quote a
 *       vendor's error body or a caller's input.</li>
 *   <li>URLs lose their query string, like the access log of gateway-edge.</li>
 * </ul>
 */
final class RedactingSpanExporter implements SpanExporter {

    private static final AttributeKey<String> EXCEPTION_TYPE = AttributeKey.stringKey("exception.type");
    /** Where the servlet, reactive, RestClient, OkHttp and Spring Cloud Gateway observations put the URL. */
    private static final List<AttributeKey<String>> URLS =
            List.of(AttributeKey.stringKey("http.url"), AttributeKey.stringKey("http.uri"));

    private final SpanExporter delegate;

    RedactingSpanExporter(SpanExporter delegate) {
        this.delegate = delegate;
    }

    @Override
    public CompletableResultCode export(Collection<SpanData> spans) {
        return delegate.export(spans.stream().<SpanData>map(Redacted::new).toList());
    }

    @Override
    public CompletableResultCode flush() {
        return delegate.flush();
    }

    @Override
    public CompletableResultCode shutdown() {
        return delegate.shutdown();
    }

    private static final class Redacted extends DelegatingSpanData {

        private final Attributes attributes;
        private final List<EventData> events;
        private final StatusData status;

        Redacted(SpanData span) {
            super(span);
            this.attributes = withoutQueries(span.getAttributes());
            this.events = span.getEvents().stream().map(Redacted::typeOnly).toList();
            this.status = StatusData.create(span.getStatus().getStatusCode(), "");
        }

        private static Attributes withoutQueries(Attributes original) {
            var result = original.toBuilder();
            for (AttributeKey<String> key : URLS) {
                String url = original.get(key);
                int query = url == null ? -1 : url.indexOf('?');
                if (query >= 0) {
                    result.put(key, url.substring(0, query));
                }
            }
            return result.build();
        }

        private static EventData typeOnly(EventData event) {
            String type = event.getAttributes().get(EXCEPTION_TYPE);
            return EventData.create(event.getEpochNanos(), event.getName(),
                    type == null ? Attributes.empty() : Attributes.of(EXCEPTION_TYPE, type));
        }

        @Override
        public Attributes getAttributes() {
            return attributes;
        }

        @Override
        public List<EventData> getEvents() {
            return events;
        }

        @Override
        public StatusData getStatus() {
            return status;
        }
    }
}
