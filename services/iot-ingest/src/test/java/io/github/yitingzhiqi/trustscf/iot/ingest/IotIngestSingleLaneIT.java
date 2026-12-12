package io.github.yitingzhiqi.trustscf.iot.ingest;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.BeforeAll;
import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = "trustscf.iot.mqtt.workers=1")
class IotIngestSingleLaneIT extends IotIngestIT {

    @BeforeAll
    void verifySingleLaneConfiguration() {
        assertThat(properties.mqtt().workers()).isEqualTo(1);
    }
}
