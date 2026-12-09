package io.github.yitingzhiqi.trustscf.flink.iot;

import java.io.PrintStream;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/**
 * Command line for {@link BatchVerifier}, shipped in the job jar (JDK 21):
 * <pre>
 * java -cp flink-jobs.jar io.github.yitingzhiqi.trustscf.flink.iot.VerifyBatchTool \
 *     --batch BATCH-00000 --window 20261209T0800Z [--window-size PT10M]
 * </pre>
 * Connection settings come from the same environment variables as the job ({@code TRUSTSCF_ENV},
 * {@code S3_*}, {@code TRUSTSCF_LEDGER_URL}). Exit code: 0 MATCH, 1 MISMATCH, 2 NOT_ANCHORED,
 * 3 OBJECT_MISSING, 64 usage error.
 */
public final class VerifyBatchTool {

    private VerifyBatchTool() {
    }

    public static void main(String[] args) {
        System.exit(run(args, System.getenv(), System.out, System.err));
    }

    static int run(String[] args, Map<String, String> env, PrintStream out, PrintStream err) {
        Map<String, String> options;
        long windowStart;
        Duration window;
        String trustscfEnv = env.getOrDefault("TRUSTSCF_ENV", "dev");
        try {
            options = options(args);
            windowStart = BatchKeys.parseWindowStart(required(options, "--window"));
            window = Duration.parse(options.getOrDefault("--window-size", env.getOrDefault("ANCHOR_WINDOW", "PT10M")));
            BatchKeys.businessKey(trustscfEnv, options.get("--batch"), windowStart);
        } catch (IllegalArgumentException | java.time.format.DateTimeParseException e) {
            err.println(e.getMessage());
            err.println("Usage: VerifyBatchTool --batch <batchId> --window <20261209T0800Z> [--window-size PT10M]");
            return 64;
        }
        try (ObjectStore store = S3ObjectStore.open(JobConfig.s3FromEnv(env));
                LedgerClient ledger = new HttpLedgerClient(JobConfig.ledgerFromEnv(env))) {
            return print(new BatchVerifier(trustscfEnv, store, ledger)
                    .verify(options.get("--batch"), windowStart, window.toMillis()), out);
        }
    }

    static int print(BatchVerifier.Report report, PrintStream out) {
        out.println("status:          " + report.status());
        out.println("anchor key:      " + report.anchorKey());
        out.println("object key:      " + report.objectKey());
        out.println("readings:        " + report.readings());
        out.println("recomputed root: " + report.recomputedRoot());
        out.println("on-chain root:   " + report.onChainRoot());
        report.problems().forEach(p -> out.println("problem:         " + p));
        return switch (report.status()) {
            case MATCH -> 0;
            case MISMATCH -> 1;
            case NOT_ANCHORED -> 2;
            case OBJECT_MISSING -> 3;
        };
    }

    private static Map<String, String> options(String[] args) {
        Map<String, String> options = new HashMap<>();
        for (int i = 0; i < args.length; i += 2) {
            if (!args[i].startsWith("--") || i + 1 >= args.length) {
                throw new IllegalArgumentException("Bad argument: " + args[i]);
            }
            options.put(args[i], args[i + 1]);
        }
        required(options, "--batch");
        return options;
    }

    private static String required(Map<String, String> options, String name) {
        String value = options.get(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing " + name);
        }
        return value;
    }
}
