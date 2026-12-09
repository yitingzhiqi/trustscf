package io.github.yitingzhiqi.trustscf.demo;

import java.time.Instant;

/** A placeholder record that shows the persistence wiring; no business meaning. */
record DemoOrder(long id, String sku, int quantity, Instant createdAt) {
}
