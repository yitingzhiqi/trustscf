package io.github.yitingzhiqi.trustscf.recondatagen;

import io.github.yitingzhiqi.trustscf.reconcile.api.ReconDocument;
import java.net.URI;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Command-line options. Every value has a default, so {@code java -jar recon-datagen.jar} alone
 * generates batch BATCH-00000 with one of each difference against a local ledger and reconcile.
 *
 * @param ledgerUrl ledger base URL for anchoring; null skips anchoring (arbitration then says UNDECIDABLE)
 * @param reconcileUrl reconcile base URL; null skips submission
 * @param out optional JSON file with the submitted documents and the manifest
 * @param run ask reconcile to run once the documents are in, and print the findings
 */
public record DatagenConfig(String batchNo, int orders, long seed, LocalDate date, Map<Injection, Integer> inject,
        URI ledgerUrl, URI reconcileUrl, Path out, boolean run) {

    public static final String USAGE = """
            Usage: java -jar recon-datagen.jar [options]   (all data is synthetic)
              --batch S            batch number (default BATCH-00000)
              --orders N           order chains in the batch, 1..10000 (default 12)
              --seed N             seed for reproducible documents (default 42)
              --date YYYY-MM-DD    order date; receipts +2 days, invoices +3, payments +30 (default 2026-12-09)
              --inject SPEC        differences after anchoring, e.g. missing-receipt=1,invoice-amount=2,
                                   'all' = one of each (default), 'none' = clean batch. Names:
                                   %s
              --ledger-url URL     ledger base URL for anchoring (default http://localhost:8080, 'none' to skip)
              --reconcile-url URL  reconcile base URL (default http://localhost:8081, 'none' to skip)
              --out PATH           also write documents and manifest as JSON
              --run                reconcile the batch afterwards and print the findings
            """.formatted(String.join(", ",
            java.util.Arrays.stream(Injection.values()).map(Injection::cliName).toList()));

    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,39}");

    public DatagenConfig {
        require(ID.matcher(batchNo).matches(), "--batch: letters, digits, '.', '_', '-' only, at most "
                + ReconDocument.MAX_ID_LENGTH + " characters");
        require(orders >= 1 && orders <= 10_000, "--orders must be 1..10000");
        inject = Collections.unmodifiableMap(new EnumMap<>(inject.isEmpty() ? new EnumMap<>(Injection.class) : inject));
        int needed = inject.values().stream().mapToInt(Integer::intValue).sum();
        require(needed <= orders, "--inject needs " + needed + " orders but --orders is " + orders);
    }

    public static DatagenConfig parse(String[] args) {
        String batch = "BATCH-00000";
        int orders = 12;
        long seed = 42;
        LocalDate date = LocalDate.of(2026, 12, 9);
        Map<Injection, Integer> inject = all();
        URI ledger = URI.create("http://localhost:8080");
        URI reconcile = URI.create("http://localhost:8081");
        Path out = null;
        boolean run = false;
        for (int i = 0; i < args.length; i++) {
            String option = args[i];
            if (option.equals("--run")) {
                run = true;
                continue;
            }
            if (option.equals("--help") || option.equals("-h")) {
                throw new IllegalArgumentException("help");
            }
            require(i + 1 < args.length, option + " needs a value");
            String value = args[++i];
            switch (option) {
                case "--batch" -> batch = value;
                case "--orders" -> orders = Integer.parseInt(value);
                case "--seed" -> seed = Long.parseLong(value);
                case "--date" -> date = LocalDate.parse(value);
                case "--inject" -> inject = parseInject(value);
                case "--ledger-url" -> ledger = url(value);
                case "--reconcile-url" -> reconcile = url(value);
                case "--out" -> out = Path.of(value);
                default -> throw new IllegalArgumentException("Unknown option " + option);
            }
        }
        return new DatagenConfig(batch, orders, seed, date, inject, ledger, reconcile, out, run);
    }

    static Map<Injection, Integer> parseInject(String spec) {
        if (spec.equals("none")) {
            return Map.of();
        }
        if (spec.equals("all")) {
            return all();
        }
        var result = new EnumMap<Injection, Integer>(Injection.class);
        for (String part : spec.split(",")) {
            String[] kv = part.trim().split("=", 2);
            int count = kv.length == 2 ? Integer.parseInt(kv[1]) : 1;
            require(count >= 0, "--inject counts must be >= 0");
            result.merge(Injection.fromCli(kv[0]), count, Integer::sum);
        }
        return result;
    }

    private static Map<Injection, Integer> all() {
        var all = new EnumMap<Injection, Integer>(Injection.class);
        for (Injection i : Injection.values()) {
            all.put(i, 1);
        }
        return all;
    }

    private static URI url(String value) {
        return value.equals("none") ? null : URI.create(value.endsWith("/") ? value.substring(0, value.length() - 1)
                : value);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }
}
