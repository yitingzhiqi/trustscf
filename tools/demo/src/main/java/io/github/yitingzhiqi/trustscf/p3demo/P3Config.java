package io.github.yitingzhiqi.trustscf.p3demo;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Command-line options of the P3 demo driver (T307). It needs no secret: the services hold the model key and the
 * storage credentials themselves, and the demo calls them with the identity headers gateway-edge would forward.
 *
 * @param batchOk  the shipment batch whose readings stayed within 2-8 °C (stories A and C)
 * @param batchHot the shipment batch with a warm spell (story B)
 * @param runId    prefix of every Idempotency-Key: the same id replays the same run
 * @param state    file the {@code story} phase writes (the run ids) and the {@code tampered} phase reads
 * @param waitFor  how long to wait for asynchronous work: indexing, events, anchoring
 */
record P3Config(URI scfUrl, URI reconcileUrl, URI ledgerUrl, URI knowledgeUrl, URI agentUrl, String batchOk,
        String batchHot, String runId, Phase phase, Path state, Duration waitFor) {

    enum Phase { STORY, TAMPERED, PLANT }

    static final String USAGE = """
            Usage: java -jar demo.jar p3 [options]   (normally started by tools/demo/run-p3-demo.sh)
              --scf-url URL        scf-core   (default http://127.0.0.1:38081)
              --reconcile-url URL  reconcile  (default http://127.0.0.1:38082)
              --ledger-url URL     ledger     (default http://127.0.0.1:38080)
              --knowledge-url URL  knowledge  (default http://127.0.0.1:38084)
              --agent-url URL      risk-agent (default http://127.0.0.1:38085)
              --batch-ok ID        batch without excursions (default BATCH-00000)
              --batch-hot ID       batch with a warm spell (default BATCH-00001)
              --run-id ID          prefix of every Idempotency-Key (default: a new one per start)
              --phase NAME         story (default), tampered, or plant (only import the planted
                                   policy: the web demo, T605)
              --state FILE         run ids written by story, read by tampered (required)
              --wait DUR           indexing, events and anchoring (default PT300S)
            """;

    private static final Set<String> OPTIONS = Set.of("--scf-url", "--reconcile-url", "--ledger-url",
            "--knowledge-url", "--agent-url", "--batch-ok", "--batch-hot", "--run-id", "--phase", "--state", "--wait");
    /** Same rule as scf-core's batch numbers (T111). */
    private static final Pattern BATCH = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,39}");
    private static final Pattern RUN_ID = Pattern.compile("[A-Za-z0-9-]{1,40}");

    static P3Config parse(String[] args) {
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
        if (!o.containsKey("--state")) {
            throw new IllegalArgumentException("--state is required");
        }
        Phase phase = switch (o.getOrDefault("--phase", "story")) {
            case "story" -> Phase.STORY;
            case "tampered" -> Phase.TAMPERED;
            case "plant" -> Phase.PLANT;
            default -> throw new IllegalArgumentException("--phase must be story, tampered or plant");
        };
        String batchOk = matching(o, "--batch-ok", "BATCH-00000", BATCH);
        String batchHot = matching(o, "--batch-hot", "BATCH-00001", BATCH);
        if (batchOk.equals(batchHot)) {
            throw new IllegalArgumentException("--batch-ok and --batch-hot must differ");
        }
        String runId = matching(o, "--run-id", "P3-" + Long.toString(System.currentTimeMillis(), 36).toUpperCase(),
                RUN_ID);
        Duration wait = Duration.parse(o.getOrDefault("--wait", "PT300S"));
        if (wait.isNegative() || wait.isZero()) {
            throw new IllegalArgumentException("--wait must be positive");
        }
        return new P3Config(url(o, "--scf-url", "http://127.0.0.1:38081"),
                url(o, "--reconcile-url", "http://127.0.0.1:38082"), url(o, "--ledger-url", "http://127.0.0.1:38080"),
                url(o, "--knowledge-url", "http://127.0.0.1:38084"), url(o, "--agent-url", "http://127.0.0.1:38085"),
                batchOk, batchHot, runId, phase, Path.of(o.get("--state")), wait);
    }

    private static String matching(Map<String, String> o, String key, String fallback, Pattern pattern) {
        String value = o.getOrDefault(key, fallback);
        if (!pattern.matcher(value).matches()) {
            throw new IllegalArgumentException(key + " must match " + pattern.pattern());
        }
        return value;
    }

    private static URI url(Map<String, String> o, String key, String fallback) {
        URI uri = URI.create(o.getOrDefault(key, fallback));
        if (!"http".equals(uri.getScheme()) && !"https".equals(uri.getScheme())) {
            throw new IllegalArgumentException(key + " must be an http(s) URL");
        }
        return uri;
    }
}
