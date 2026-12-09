package io.github.yitingzhiqi.trustscf.p1demo;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class P1DemoFormatTest {

    @Test
    void moneyAlwaysShowsTwoDecimals() {
        assertThat(P1Demo.money(Api.JSON.readTree("86.5"))).isEqualTo("86.50");
        assertThat(P1Demo.money(Api.JSON.readTree("103800.0"))).isEqualTo("103800.00");
        assertThat(P1Demo.money(Api.JSON.readTree("\"0.01\""))).isEqualTo("0.01");
    }

    @Test
    void shortHashDropsThePrefixAndKeepsShortValues() {
        assertThat(P1Demo.shortHash("0x" + "ab".repeat(32))).isEqualTo("abababababab…");
        assertThat(P1Demo.shortHash("mem-1")).isEqualTo("mem-1");
        assertThat(P1Demo.shortHash("")).isEmpty();
    }
}
