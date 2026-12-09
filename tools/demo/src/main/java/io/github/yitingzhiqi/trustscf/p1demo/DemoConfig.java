package io.github.yitingzhiqi.trustscf.p1demo;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Command-line options of the demo driver. The operator token is read from the environment only, so it
 * never shows up in a process list or a shell history.
 */
record DemoConfig(URI scfUrl, URI reconcileUrl, URI ledgerUrl, String batchNo, String runId, String iotEnv,
        Duration ledgerWait, String operatorToken) {

    static final String TOKEN_ENV = "TRUSTSCF_SCF_FINANCING_OPERATOR_TOKEN";

    static final String USAGE = """
            Usage: java -jar demo-p1.jar [options]   (normally started by tools/demo/run-p1-demo.sh)
              --scf-url URL        scf-core       (default http://127.0.0.1:18081)
              --reconcile-url URL  reconcile      (default http://127.0.0.1:18082)
              --ledger-url URL     ledger         (default http://127.0.0.1:18080)
              --batch ID           shipment batch, also the reconcile batch (default BATCH-00000)
              --run-id ID          prefix of every Idempotency-Key; the same id replays the same run
                                   (default: derived from the current time)
              --iot-env NAME       TRUSTSCF_ENV of the IoT pipeline, to list its anchors (default dev)
              --ledger-wait DUR    how long to wait for the outbox to reach the ledger (default PT60S)
            Environment: %s (the operator secret scf-core was started with, at least 32 bytes)
            """.formatted(TOKEN_ENV);

    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,23}");
    private static final Set<String> OPTIONS = Set.of("--scf-url", "--reconcile-url", "--ledger-url", "--batch",
            "--run-id", "--iot-env", "--ledger-wait");

    static DemoConfig parse(String[] args, Map<String, String> env) {
        Map<String, String> o = new HashMap<>();
        for (int i = 0; i < args.length; i++) {
            String key = args[i];
            if ("--help".equals(key) || "-h".equals(key)) {
                throw new IllegalArgumentException("help");
            }
            if (!OPTIONS.contains(key) || i + 1 >= args.length) {
                throw new IllegalArgumentException("Unknown option or missing value: " + key);
            }
            o.put(key, args[++i]);
        }
        String token = env.get(TOKEN_ENV);
        if (token == null || token.getBytes(java.nio.charset.StandardCharsets.UTF_8).length < 32) {
            throw new IllegalArgumentException(TOKEN_ENV + " must be set to the operator secret (at least 32 bytes)");
        }
        String batch = id("--batch", o.getOrDefault("--batch", "BATCH-00000"));
        String runId = id("--run-id", o.getOrDefault("--run-id",
                "demo-" + Long.toString(Instant.now().getEpochSecond(), 36)));
        Duration wait = Duration.parse(o.getOrDefault("--ledger-wait", "PT60S"));
        if (wait.isNegative() || wait.isZero()) {
            throw new IllegalArgumentException("--ledger-wait must be positive");
        }
        return new DemoConfig(url(o, "--scf-url", "http://127.0.0.1:18081"),
                url(o, "--reconcile-url", "http://127.0.0.1:18082"), url(o, "--ledger-url", "http://127.0.0.1:18080"),
                batch, runId, id("--iot-env", o.getOrDefault("--iot-env", "dev")), wait, token);
    }

    private static URI url(Map<String, String> o, String key, String fallback) {
        URI uri = URI.create(o.getOrDefault(key, fallback));
        if (!"http".equals(uri.getScheme()) && !"https".equals(uri.getScheme())) {
            throw new IllegalArgumentException(key + " must be an http(s) URL");
        }
        return uri;
    }

    /** Short ids without colons: they end up in ledger business keys and Idempotency-Keys. */
    private static String id(String key, String value) {
        if (!ID.matcher(value).matches()) {
            throw new IllegalArgumentException(key + " must match " + ID.pattern());
        }
        return value;
    }

    /** Never prints the operator token. */
    @Override
    public String toString() {
        return "DemoConfig[scf=" + scfUrl + ", reconcile=" + reconcileUrl + ", ledger=" + ledgerUrl + ", batch="
                + batchNo + ", runId=" + runId + ", iotEnv=" + iotEnv + ", ledgerWait=" + ledgerWait
                + ", operatorToken=***]";
    }
}
