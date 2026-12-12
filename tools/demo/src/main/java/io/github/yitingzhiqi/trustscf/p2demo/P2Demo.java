package io.github.yitingzhiqi.trustscf.p2demo;

import io.github.yitingzhiqi.trustscf.demo.fisco.ChainMode;
import io.github.yitingzhiqi.trustscf.demo.fisco.FiscoReceipts;
import io.github.yitingzhiqi.trustscf.p1demo.Api;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import tools.jackson.databind.JsonNode;

/**
 * P2 demo driver (T208): document question answering over the contracts and policies of the cold-chain fruit
 * story, after run-p2-demo.sh imported them with doc-datagen.
 *
 * <ol>
 *   <li>{@code story}: every version is indexed (Milvus + Elasticsearch) and its hash is on chain; three
 *       questions (the current price of the revised contract, a contract-versus-policy conflict answered side
 *       by side, and a question the documents cannot answer); the retrieval debug of the first question</li>
 *   <li>{@code tampered} (section D): after the script edited the contract's original in S3, verification fails and the
 *       same question no longer uses the edited text</li>
 * </ol>
 *
 * Only reads and questions: nothing here changes knowledge's state, so the driver can run again at will.
 */
public final class P2Demo {

    private static final Set<Integer> OK = Set.of(200);

    private final P2Config config;
    private final Story story;
    private final Api api;
    private final PrintStream out;
    private final ChainMode chainMode;

    P2Demo(P2Config config, Story story, Api api, PrintStream out) {
        this(config, story, api, out, ChainMode.MEMORY);
    }

    P2Demo(P2Config config, Story story, Api api, PrintStream out, ChainMode chainMode) {
        this.config = config;
        this.story = story;
        this.api = api;
        this.out = out;
        this.chainMode = chainMode;
    }

    public static void main(String[] args) {
        P2Config config;
        ChainMode chainMode;
        Story story;
        try {
            config = P2Config.parse(args);
            chainMode = ChainMode.parse(System.getenv("CHAIN"));
            story = Story.from(Api.JSON.readTree(Files.readString(config.manifest())));
        } catch (IllegalArgumentException | IOException e) {
            boolean help = "help".equals(e.getMessage());
            if (!help) {
                System.err.println(e.getMessage());
            }
            System.err.print(P2Config.USAGE);
            System.exit(help ? 0 : 64);
            return;
        }
        try {
            new P2Demo(config, story, new Api(), System.out, chainMode).run();
        } catch (Api.DemoException e) {
            System.err.println("DEMO FAILED: " + e.getMessage());
            System.exit(1);
        }
    }

    void run() {
        if (config.phase() == P2Config.Phase.STORY) {
            documents();
            section("B. Questions (hybrid search, rerank, Qwen answers only from verified passages)");
            ask("B1", "current terms of the revised contract", story.price());
            ask("B2", "contract and policy disagree: both, each cited", story.conflict());
            ask("B3", "nothing in the documents answers it", story.refusal());
            retrievalDebug();
        } else {
            tampered();
        }
    }

    // ------------------------------------------------------------------ A. documents
    void documents() {
        section("A. Documents: originals in S3, SHA-256 on chain, chunks in Milvus and Elasticsearch");
        Instant deadline = Instant.now().plus(config.waitFor());
        List<Story.Doc> latest = story.latest();
        for (Story.Doc d : latest) {
            JsonNode[] index = new JsonNode[1];
            boolean indexed = poll(deadline, () -> {
                index[0] = api.get(doc(d, "/index"), OK).body();
                String status = index[0].path("status").asString();
                if ("FAILED".equals(status)) {
                    throw new Api.DemoException(d.key() + " failed to index: " + index[0].path("error").asString(""));
                }
                return "INDEXED".equals(status);
            });
            if (!indexed) {
                throw new Api.DemoException(d.key() + " not indexed within " + config.waitFor() + " (status "
                        + index[0].path("status").asString() + ", see knowledge.log)");
            }
        }
        Map<String, String> tx = new HashMap<>();
        for (Story.Doc d : story.documents()) {
            JsonNode[] v = new JsonNode[1];
            boolean onChain = poll(deadline, () -> {
                v[0] = api.get(doc(d, "/verification"), OK).body();
                return "MATCH".equals(v[0].path("status").asString());
            });
            if (!onChain) {
                throw new Api.DemoException(d.key() + " not verified against the chain within " + config.waitFor()
                        + " (status " + v[0].path("status").asString() + ")");
            }
        }
        JsonNode receipts = api.get(ledger(FiscoReceipts.SUCCEEDED_MESSAGES), OK).body();
        for (JsonNode m : receipts) {
            tx.put(m.path("businessKey").asString(), m.path("txHash").asString(""));
        }
        List<JsonNode> fiscoReceipts = new ArrayList<>();
        for (Story.Doc d : story.documents()) {
            JsonNode version = api.get(doc(d, ""), OK).body();
            JsonNode index = api.get(doc(d, "/index"), OK).body();
            String anchor = version.path("anchorKey").asString();
            String chunks = "INDEXED".equals(index.path("status").asString())
                    ? index.path("chunks").asInt() + " chunks" : index.path("status").asString().toLowerCase();
            String transaction = shorten(tx.getOrDefault(anchor, ""), 18);
            if (chainMode == ChainMode.FISCO) {
                JsonNode receipt = FiscoReceipts.requireReceipt(receipts, anchor, version.path("contentHash").asString());
                fiscoReceipts.add(receipt);
                transaction = receipt.path("txHash").asString("") + " block " + receipt.path("blockNumber").asString();
            }
            out.printf("  [A1] %-30s %-8s sha256 %s  %s tx %s  %s%n", d.key(), d.type(),
                    shorten(version.path("contentHash").asString(), 12), anchor, transaction, chunks);
        }
        if (chainMode == ChainMode.FISCO) {
            FiscoReceipts.verify(fiscoReceipts);
        }
        step("A2", "verification", story.documents().size() + " versions re-hashed from S3: MATCH with the chain; "
                + latest.size() + " latest versions searchable (older ones superseded, ADR-0016)");
    }

    // ------------------------------------------------------------------ B. questions
    JsonNode ask(String label, String what, Story.Question q) {
        JsonNode answer = answer(q.text());
        out.println("  [" + label + "] " + what);
        printAnswer(q.text(), answer);
        List<String> problems = Checks.check(answer, q);
        if (!problems.isEmpty()) {
            throw new Api.DemoException(label + " " + String.join("; ", problems));
        }
        return answer;
    }

    void retrievalDebug() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("query", story.price().text());
        body.put("topK", 3);
        body.put("debug", true);
        JsonNode result = api.post(knowledge("/api/knowledge/search"), null, body, null, OK).body();
        JsonNode debug = result.path("debug");
        step("B4", "how B1's passages were found (search debug)", debug.path("vector").size() + " vector and "
                + debug.path("keyword").size() + " BM25 candidates, " + debug.path("fused").size()
                + " after RRF, " + debug.path("reranked").size() + " reranked");
        out.println("       rank  chunk                              vector  BM25  RRF     chunk  doc   combined");
        Map<String, JsonNode> reranked = new HashMap<>();
        for (JsonNode r : debug.path("reranked")) {
            reranked.put(r.path("chunkId").asString(), r);
        }
        for (JsonNode h : result.path("hits")) {
            JsonNode r = reranked.get(h.path("chunkId").asString());
            out.printf("       %-5d %-34s %-7s %-5s %.4f  %s  %s  %s%n", h.path("rank").asInt(),
                    h.path("chunkId").asString(), rank(h.path("vectorRank")), rank(h.path("keywordRank")),
                    h.path("rrfScore").asDouble(), score(h.path("rerankScore")), score(h.path("documentScore")),
                    r == null ? "-" : score(r.path("combined")));
        }
        if (result.path("hits").isEmpty()
                || !story.purchase().docId().equals(result.path("hits").get(0).path("docId").asString())) {
            throw new Api.DemoException("B4 expected " + story.purchase().docId() + " first");
        }
        if (!result.path("degraded").isEmpty()) {
            out.println("       degraded: " + result.path("degraded"));
        }
    }

    // ------------------------------------------------------------------ C. tampering
    void tampered() {
        Story.Doc d = story.purchase();
        section("D. After the edit: knowledge re-hashes the original and compares it with the chain");
        JsonNode v = api.get(doc(d, "/verification"), OK).body();
        step("D1", d.key() + " verification", v.path("status").asString() + "  stored " + abbrev(v, "storedHash")
                + " vs on chain " + abbrev(v, "onChainHash"));
        if (!"MISMATCH".equals(v.path("status").asString())) {
            throw new Api.DemoException("D1 expected MISMATCH for the edited original, got " + v.path("status"));
        }
        story.previous(d).ifPresent(p -> {
            JsonNode pv = api.get(doc(p, "/verification"), OK).body();
            step("D1'", p.key() + " verification", pv.path("status").asString() + " (untouched)");
            if (!"MATCH".equals(pv.path("status").asString())) {
                throw new Api.DemoException("D1' expected MATCH for the untouched version, got " + pv.path("status"));
            }
        });
        JsonNode answer = answer(story.price().text());
        out.println("  [D2] the same question as B1");
        printAnswer(story.price().text(), answer);
        List<String> problems = Checks.checkTampered(answer, d.docId(), d.version(), config.tamperedValue());
        if (!problems.isEmpty()) {
            throw new Api.DemoException("D2 " + String.join("; ", problems));
        }
        step("D3", "result", "the edited figure " + config.tamperedValue() + " is not used; the reader is told "
                + d.key() + " was changed after it was anchored");
    }

    // ------------------------------------------------------------------ helpers
    private JsonNode answer(String question) {
        return api.post(knowledge("/api/knowledge/answer"), null, Map.of("question", question), null, OK).body();
    }

    private void printAnswer(String question, JsonNode a) {
        out.println("       Q: " + question);
        String text = a.path("answer").asString("").strip().replace("\n", "\n          ");
        out.println("       A: " + text);
        if (!a.path("answered").asBoolean(false)) {
            out.println("       refused: " + a.path("refusalReason").asString(""));
        }
        for (JsonNode c : a.path("citations")) {
            out.printf("       [%d] %s:v%d  %s  %s, chars %d-%d%n", c.path("number").asInt(),
                    c.path("docId").asString(), c.path("version").asInt(), c.path("section").asString(),
                    c.path("verification").asString(), c.path("startOffset").asInt(), c.path("endOffset").asInt());
        }
        for (JsonNode w : a.path("warnings")) {
            out.println("       warning " + w.path("type").asString() + " " + w.path("docId").asString("")
                    + (w.path("version").isNumber() ? ":v" + w.path("version").asInt() : "") + ": "
                    + w.path("message").asString(""));
        }
    }

    private boolean poll(Instant deadline, BooleanSupplier done) {
        while (true) {
            if (done.getAsBoolean()) {
                return true;
            }
            if (Instant.now().isAfter(deadline)) {
                return false;
            }
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    private URI doc(Story.Doc d, String suffix) {
        return knowledge("/api/knowledge/documents/" + d.docId() + "/versions/" + d.version() + suffix);
    }

    private URI knowledge(String path) {
        return config.knowledgeUrl().resolve(path);
    }

    private URI ledger(String path) {
        return config.ledgerUrl().resolve(path);
    }

    private void section(String title) {
        out.println();
        out.println("== " + title);
    }

    private void step(String label, String what, String result) {
        out.println("  [" + label + "] " + what + ": " + result);
    }

    private static String rank(JsonNode n) {
        return n.isNumber() ? String.valueOf(n.asInt()) : "-";
    }

    private static String score(JsonNode n) {
        return n.isNumber() ? String.format("%.2f", n.asDouble()) : "-   ";
    }

    private static String abbrev(JsonNode v, String field) {
        return shorten(v.path(field).asString(""), 12);
    }

    static String shorten(String s, int max) {
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }
}
