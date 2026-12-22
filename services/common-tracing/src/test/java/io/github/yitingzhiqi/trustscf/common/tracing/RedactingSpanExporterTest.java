package io.github.yitingzhiqi.trustscf.common.tracing;

import static org.assertj.core.api.Assertions.assertThat;

import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import org.junit.jupiter.api.Test;

class RedactingSpanExporterTest {

    @Test
    void keepsTheExceptionTypeAndThePathButNoMessageStackTraceOrQuery() {
        List<SpanData> exported = new ArrayList<>();
        SpanExporter store = new SpanExporter() {
            @Override
            public CompletableResultCode export(Collection<SpanData> spans) {
                exported.addAll(spans);
                return CompletableResultCode.ofSuccess();
            }

            @Override
            public CompletableResultCode flush() {
                return CompletableResultCode.ofSuccess();
            }

            @Override
            public CompletableResultCode shutdown() {
                return CompletableResultCode.ofSuccess();
            }
        };
        try (var provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(new RedactingSpanExporter(store))).build()) {
            var failure = new IllegalStateException("vendor said: private prompt");
            provider.get("test").spanBuilder("call").startSpan()
                    .setAttribute("http.url", "http://ledger:8080/verify?hash=private")
                    .setAttribute("http.uri", "/plain")
                    .setAttribute("outcome", "SERVER_ERROR")
                    .recordException(failure)
                    .setStatus(StatusCode.ERROR, failure.getMessage())
                    .end();
        }

        assertThat(exported).singleElement().satisfies(span -> {
            assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
            assertThat(span.getStatus().getDescription()).isEmpty();
            var attributes = span.getAttributes().asMap().toString();
            assertThat(attributes).contains("http://ledger:8080/verify", "/plain", "SERVER_ERROR")
                    .doesNotContain("private");
            assertThat(span.getEvents()).singleElement().satisfies(event -> {
                assertThat(event.getName()).isEqualTo("exception");
                assertThat(event.getAttributes().asMap().values()).map(Object::toString)
                        .containsExactly("java.lang.IllegalStateException");
            });
        });
    }
}
