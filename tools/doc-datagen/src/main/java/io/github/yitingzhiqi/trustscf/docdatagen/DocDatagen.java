package io.github.yitingzhiqi.trustscf.docdatagen;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** Entry point: {@code make doc-datagen ARGS="..."}. See tools/doc-datagen/README.md. */
public final class DocDatagen {

    private DocDatagen() {
    }

    public static void main(String[] args) throws IOException {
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
        try {
            run(config, config.knowledgeUrl() == null ? null : new KnowledgeImporter(config.knowledgeUrl()),
                    System.out);
        } catch (IllegalStateException e) {
            System.err.println(e.getMessage());
            System.exit(1);
        }
    }

    /** Generates, writes and optionally imports; returns every version in import order. */
    static List<GeneratedDocument> run(DatagenConfig config, KnowledgeImporter importer, PrintStream out)
            throws IOException {
        var generator = new DocumentGenerator(config.seed(), config.date());
        List<GeneratedDocument> all = new ArrayList<>(generator.generate(config.contracts(), config.policies()));
        List<GeneratedDocument> contracts = all.stream().filter(d -> d.type().equals("CONTRACT")).toList();
        for (int i = 0; i < config.revise(); i++) {
            all.add(generator.revise(contracts.get(i)));
        }

        Files.createDirectories(config.out());
        var manifest = new ArrayList<Map<String, Object>>();
        for (GeneratedDocument doc : all) {
            String file = doc.docId() + ".v" + doc.version() + ".md";
            Files.writeString(config.out().resolve(file), doc.markdown(), StandardCharsets.UTF_8);
            var entry = new LinkedHashMap<String, Object>();
            entry.put("docId", doc.docId());
            entry.put("version", doc.version());
            entry.put("type", doc.type());
            entry.put("title", doc.title());
            entry.put("file", file);
            entry.put("facts", doc.facts());
            if (importer != null) {
                var result = importer.importVersion(doc);
                if (result.version() != doc.version()) {
                    // The knowledge database already held other versions of this id (an earlier run with
                    // another seed). Record what knowledge assigned so the manifest stays truthful.
                    out.println("note: " + doc.docId() + " was stored as v" + result.version());
                }
                entry.put("knowledgeVersion", result.version());
                entry.put("anchorKey", result.anchorKey());
                entry.put("contentHash", result.contentHash());
                out.printf("%-28s v%-2d %-8s %-9s %s%n", doc.docId(), result.version(),
                        result.created() ? "created" : "replayed", result.anchorStatus(), result.anchorKey());
            }
            manifest.add(entry);
        }
        Map<String, Object> file = new LinkedHashMap<>();
        file.put("seed", config.seed());
        file.put("note", "Synthetic data for the TrustSCF demo; no real company or person.");
        file.put("documents", manifest);
        JsonMapper mapper = JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build();
        Files.writeString(config.out().resolve("manifest.json"), mapper.writeValueAsString(file),
                StandardCharsets.UTF_8);
        out.println("Wrote " + all.size() + " documents and manifest.json to " + config.out());
        return all;
    }
}
