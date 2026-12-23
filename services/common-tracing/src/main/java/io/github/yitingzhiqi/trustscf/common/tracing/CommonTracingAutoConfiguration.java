package io.github.yitingzhiqi.trustscf.common.tracing;

import io.micrometer.tracing.exporter.SpanExportingPredicate;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.micrometer.tracing.opentelemetry.autoconfigure.OpenTelemetryTracingAutoConfiguration;
import org.springframework.boot.micrometer.tracing.opentelemetry.autoconfigure.SpanExporters;
import org.springframework.context.annotation.Bean;

/** What every traced service adds to Spring Boot's own tracing setup (ADR-0038). */
@AutoConfiguration(before = OpenTelemetryTracingAutoConfiguration.class)
public class CommonTracingAutoConfiguration {

    /**
     * Keeps Prometheus scrapes and Kubernetes probes out of the trace store. The filter sits at the
     * exporter, not on the observation, so the HTTP metrics of these requests stay as they were (T502).
     */
    @Bean
    SpanExportingPredicate managementRequestFilter() {
        return new ManagementRequestFilter();
    }

    /** Replaces Boot's own collection of exporters with one where every exporter sees redacted spans only. */
    @Bean
    SpanExporters redactingSpanExporters(ObjectProvider<SpanExporter> exporters) {
        return SpanExporters.of(exporters.orderedStream().<SpanExporter>map(RedactingSpanExporter::new).toList());
    }
}
