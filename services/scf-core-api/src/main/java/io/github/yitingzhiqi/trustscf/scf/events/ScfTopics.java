package io.github.yitingzhiqi.trustscf.scf.events;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Kafka topics scf-core publishes to. The deployed name carries the environment in front
 * ({@code dev.trustscf.scf.order-events}), like the IoT topic, so dev and CI sharing one broker never
 * read each other's events (AGENTS.md 5.1).
 */
public final class ScfTopics {

    /** {@link OrderEvent}s, keyed by order number: placed, shipped, received, cancelled. */
    public static final String ORDER_EVENTS = "trustscf.scf.order-events";

    /** {@link ReceivableStateChangedEvent}s, keyed by receivable number. */
    public static final String RECEIVABLE_STATE_CHANGED = "trustscf.scf.receivable-state-changed";

    private static final Pattern ENV = Pattern.compile("[a-z0-9][a-z0-9-]{0,31}");

    private ScfTopics() {
    }

    /** The topic name in one environment, e.g. {@code forEnv("dev", ORDER_EVENTS)}. */
    public static String forEnv(String env, String topic) {
        Objects.requireNonNull(topic, "topic");
        if (env == null || !ENV.matcher(env).matches()) {
            throw new IllegalArgumentException("environment name must match " + ENV.pattern() + ", got " + env);
        }
        return env + "." + topic;
    }
}
