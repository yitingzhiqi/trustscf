package io.github.yitingzhiqi.trustscf.iot.api;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Topic names. Every name starts with the environment (for example {@code dev}, {@code ci-42}),
 * so environments sharing one EMQX or Kafka never read each other's data (AGENTS.md 5.1).
 *
 * <ul>
 *   <li>MQTT, one topic per device: {@code trustscf/<env>/devices/<deviceId>/telemetry}</li>
 *   <li>Kafka, one topic for all devices: {@code <env>.trustscf.iot.telemetry}</li>
 * </ul>
 */
public final class IotTopics {

    /** Environment names and device ids: letters, digits, '-' and '_' only (no MQTT wildcards). */
    private static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private IotTopics() {
    }

    public static String telemetry(String env, String deviceId) {
        return "trustscf/" + segment(env, "env") + "/devices/" + segment(deviceId, "deviceId") + "/telemetry";
    }

    /** Filter matching every device's telemetry topic in {@code env}. */
    public static String telemetryFilter(String env) {
        return "trustscf/" + segment(env, "env") + "/devices/+/telemetry";
    }

    /**
     * Extracts the device id from a telemetry topic of {@code env}, or {@code null} when the
     * topic does not have that shape.
     */
    public static String deviceIdOf(String env, String topic) {
        var prefix = "trustscf/" + segment(env, "env") + "/devices/";
        var suffix = "/telemetry";
        if (topic == null || !topic.startsWith(prefix) || !topic.endsWith(suffix)
                || topic.length() <= prefix.length() + suffix.length()) {
            return null;
        }
        var id = topic.substring(prefix.length(), topic.length() - suffix.length());
        return isValidId(id) ? id : null;
    }

    public static String telemetryKafka(String env) {
        return segment(env, "env") + ".trustscf.iot.telemetry";
    }

    public static boolean isValidId(String value) {
        return value != null && SEGMENT.matcher(value).matches();
    }

    private static String segment(String value, String name) {
        Objects.requireNonNull(value, name);
        if (!isValidId(value)) {
            throw new IllegalArgumentException(name + " must match " + SEGMENT.pattern());
        }
        return value;
    }
}
