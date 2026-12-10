package io.github.yitingzhiqi.trustscf.p2demo;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Command-line options of the P2 demo driver (T208). It needs no secret: knowledge and the ledger hold the
 * model key and the storage credentials themselves.
 *
 * @param phase        {@code story} (documents, three questions, retrieval debug) or {@code tampered} (after
 *                     run-p2-demo.sh edited one original in S3: verification and the same question again)
 * @param tamperedValue the figure the script wrote into the edited original; required for {@code tampered}
 */
record P2Config(URI knowledgeUrl, URI ledgerUrl, Path manifest, Phase phase, Duration waitFor, String tamperedValue) {

    enum Phase { STORY, TAMPERED }

    static final String USAGE = """
            Usage: java -jar demo.jar p2 [options]   (normally started by tools/demo/run-p2-demo.sh)
              --knowledge-url URL  knowledge (default http://127.0.0.1:28083)
              --ledger-url URL     ledger    (default http://127.0.0.1:28080)
              --manifest FILE      manifest.json written by doc-datagen (required)
              --phase NAME         story (default) or tampered
              --wait DUR           how long to wait for indexing and anchoring (default PT300S)
              --tampered-value N   the figure written into the edited original (required with --phase tampered)
            """;

    private static final Set<String> OPTIONS = Set.of("--knowledge-url", "--ledger-url", "--manifest", "--phase",
            "--wait", "--tampered-value");
    private static final Pattern NUMBER = Pattern.compile("[0-9]{1,12}");

    static P2Config parse(String[] args) {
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
        if (!o.containsKey("--manifest")) {
            throw new IllegalArgumentException("--manifest is required");
        }
        Phase phase = switch (o.getOrDefault("--phase", "story")) {
            case "story" -> Phase.STORY;
            case "tampered" -> Phase.TAMPERED;
            default -> throw new IllegalArgumentException("--phase must be story or tampered");
        };
        String tampered = o.get("--tampered-value");
        if (phase == Phase.TAMPERED && (tampered == null || !NUMBER.matcher(tampered).matches())) {
            throw new IllegalArgumentException("--phase tampered needs --tampered-value, digits only");
        }
        Duration wait = Duration.parse(o.getOrDefault("--wait", "PT300S"));
        if (wait.isNegative() || wait.isZero()) {
            throw new IllegalArgumentException("--wait must be positive");
        }
        return new P2Config(url(o, "--knowledge-url", "http://127.0.0.1:28083"),
                url(o, "--ledger-url", "http://127.0.0.1:28080"), Path.of(o.get("--manifest")), phase, wait, tampered);
    }

    private static URI url(Map<String, String> o, String key, String fallback) {
        URI uri = URI.create(o.getOrDefault(key, fallback));
        if (!"http".equals(uri.getScheme()) && !"https".equals(uri.getScheme())) {
            throw new IllegalArgumentException(key + " must be an http(s) URL");
        }
        return uri;
    }
}
