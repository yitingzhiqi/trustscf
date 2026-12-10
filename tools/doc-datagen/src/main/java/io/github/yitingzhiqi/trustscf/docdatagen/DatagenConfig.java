package io.github.yitingzhiqi.trustscf.docdatagen;

import java.net.URI;
import java.nio.file.Path;
import java.time.LocalDate;

/**
 * Command-line options. Every value has a default, so {@code java -jar doc-datagen.jar} alone writes two
 * documents of each kind to {@code target/doc-datagen} without importing anything.
 *
 * @param contracts documents per contract kind (purchase, factoring, warehousing)
 * @param policies documents per policy kind (financing approval, cold chain, confirmation)
 * @param revise how many contracts also get a revised second version
 * @param knowledgeUrl knowledge base URL to import into; null only writes files
 */
public record DatagenConfig(int contracts, int policies, int revise, long seed, LocalDate date, Path out,
        URI knowledgeUrl) {

    public static final String USAGE = """
            Usage: java -jar doc-datagen.jar [options]   (all data is synthetic)
              --contracts N        documents per contract kind, 0..1000 (default 2)
              --policies N         documents per policy kind, 0..100 (default 1)
              --revise N           contracts that also get a revised version 2 (default 1)
              --seed N             seed for reproducible documents (default 42)
              --date YYYY-MM-DD    earliest signing date (default 2026-12-09)
              --out DIR            where to write <docId>.v<version>.md and manifest.json (default target/doc-datagen)
              --knowledge-url URL  import every version into knowledge, e.g. http://localhost:8083 (default none)
            """;

    public DatagenConfig {
        require(contracts >= 0 && contracts <= 1000, "--contracts must be 0..1000");
        require(policies >= 0 && policies <= 100, "--policies must be 0..100");
        require(contracts + policies > 0, "--contracts and --policies are both 0: nothing to generate");
        require(revise >= 0 && revise <= 3 * contracts, "--revise must be 0.." + 3 * contracts
                + " (at most every contract)");
    }

    public static DatagenConfig parse(String[] args) {
        int contracts = 2;
        int policies = 1;
        int revise = 1;
        long seed = 42;
        LocalDate date = LocalDate.of(2026, 12, 9);
        Path out = Path.of("target", "doc-datagen");
        URI knowledge = null;
        for (int i = 0; i < args.length; i++) {
            String option = args[i];
            if (option.equals("--help") || option.equals("-h")) {
                throw new IllegalArgumentException("help");
            }
            require(i + 1 < args.length, option + " needs a value");
            String value = args[++i];
            try {
                switch (option) {
                    case "--contracts" -> contracts = Integer.parseInt(value);
                    case "--policies" -> policies = Integer.parseInt(value);
                    case "--revise" -> revise = Integer.parseInt(value);
                    case "--seed" -> seed = Long.parseLong(value);
                    case "--date" -> date = LocalDate.parse(value);
                    case "--out" -> out = Path.of(value);
                    case "--knowledge-url" -> knowledge = value.equals("none") ? null
                            : URI.create(value.endsWith("/") ? value.substring(0, value.length() - 1) : value);
                    default -> throw new IllegalArgumentException("Unknown option " + option);
                }
            } catch (NumberFormatException | java.time.format.DateTimeParseException e) {
                throw new IllegalArgumentException(option + ": cannot read '" + value + "'", e);
            }
        }
        return new DatagenConfig(contracts, policies, revise, seed, date, out, knowledge);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }
}
