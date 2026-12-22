package io.github.yitingzhiqi.trustscf.iot.ingest;

import io.github.yitingzhiqi.trustscf.common.apidoc.ApiDocs;
import org.junit.jupiter.api.Test;

/** docs/api/iot-ingest.json matches the controllers (T613, ADR-0037); `make api-docs` rewrites it. */
class OpenApiDocsTest {

    @Test
    void committedDocumentMatchesControllers() {
        ApiDocs.forService("iot-ingest", IotIngestApplication.class)
                .title("IoT: temperature windows of a shipment batch")
                .description("""
                        Ten-minute temperature windows per batch, and a check of the original readings against the chain.
                        Devices report over MQTT, not over this API.""")
                // Device provisioning: gateway-edge has no route to it.
                .hide("/api/iot/devices/**")
                .verify();
    }
}
