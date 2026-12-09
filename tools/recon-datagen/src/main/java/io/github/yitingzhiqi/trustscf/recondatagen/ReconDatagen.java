package io.github.yitingzhiqi.trustscf.recondatagen;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** Entry point: {@code make recon-datagen ARGS="..."}. See tools/recon-datagen/README.md. */
public final class ReconDatagen {

    private ReconDatagen() {
    }

    public static void main(String[] args) throws IOException {
        PrintStream out = System.out;
        DatagenConfig config;
        try {
            config = DatagenConfig.parse(args);
        } catch (IllegalArgumentException e) {
            if (!"help".equals(e.getMessage())) {
                System.err.println(e.getMessage());
            }
            System.err.print(DatagenConfig.USAGE);
            System.exit("help".equals(e.getMessage()) ? 0 : 2);
            return;
        }
        var http = new Http(config.ledgerUrl(), config.reconcileUrl());
        Datagen.Result result;
        try {
            result = Datagen.execute(config, config.ledgerUrl() == null ? null : http,
                    config.reconcileUrl() == null ? null : http, out::println);
        } catch (IllegalStateException e) {
            System.err.println(e.getMessage());
            System.exit(1);
            return;
        }
        if (config.out() != null) {
            Map<String, Object> file = new LinkedHashMap<>();
            file.put("batchNo", config.batchNo());
            file.put("manifest", result.injected().manifest());
            file.put("documents", result.injected().documents().stream().map(Http::body).toList());
            JsonMapper mapper = JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build();
            Files.writeString(config.out(), mapper.writeValueAsString(file));
            out.println("Wrote " + config.out());
        }
        if (result.run() != null) {
            printRun(result.run(), out);
        }
    }

    private static void printRun(JsonNode run, PrintStream out) {
        out.println("Run " + run.path("runId").asLong() + (run.path("replayed").asBoolean() ? " (replayed)" : "")
                + ": " + run.path("discrepancyCount").asInt() + " discrepancies in "
                + run.path("documentCount").asInt() + " documents");
        for (JsonNode d : run.path("discrepancies")) {
            var docs = new StringBuilder();
            for (JsonNode doc : d.path("documents")) {
                docs.append(' ').append(doc.path("sourceParty").asString()).append(':')
                        .append(doc.path("docNo").asString());
            }
            out.printf("  #%-4d %-26s qtyDiff=%-6s amountDiff=%-12s%s%n", d.path("id").asLong(),
                    d.path("type").asString(), d.path("quantityDiff").asString(""),
                    d.path("amountDiff").asString(""), docs);
        }
        out.println("Arbitrate one: GET /api/reconcile/discrepancies/<id>/arbitration");
    }
}
