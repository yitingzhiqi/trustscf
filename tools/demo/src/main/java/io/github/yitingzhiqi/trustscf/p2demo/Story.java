package io.github.yitingzhiqi.trustscf.p2demo;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * The P2 story, read from doc-datagen's manifest so questions and expected figures always match the
 * documents that were imported: the revised mango purchase contract (current unit price), the cold-chain
 * policy that sets a different temperature limit than the contract (a conflict to answer side by side), and
 * a question none of the documents answers (a refusal).
 *
 * @param documents every imported version, in manifest order
 * @param purchase  the revised purchase contract at its latest version (the one the questions ask about)
 * @param policy    the cold-chain policy
 */
record Story(List<Doc> documents, Doc purchase, Doc policy, Question price, Question conflict, Question refusal) {

    /** One imported version and the facts it states, {@code label -> value} as written. */
    record Doc(String docId, int version, String type, String title, Map<String, String> facts) {

        String key() {
            return docId + ":v" + version;
        }

        String fact(String key) {
            String v = facts.get(key);
            if (v == null) {
                throw new IllegalArgumentException(key() + " has no fact " + key + " in the manifest");
            }
            return v;
        }
    }

    /**
     * @param mustCite  documents ({@code docId:vN}) the answer has to cite; empty for a refusal
     * @param mustSay   figures the answer has to contain
     * @param answered  whether an answer (true) or a refusal (false) is expected
     */
    record Question(String text, List<String> mustCite, List<String> mustSay, boolean answered) {
    }

    private static final Pattern LEADING_NUMBER = Pattern.compile("^\\s*([0-9]+(?:\\.[0-9]+)?)");
    private static final Pattern REVISION_SUFFIX = Pattern.compile("（修订版）$");

    static Story from(JsonNode manifest) {
        List<Doc> docs = new ArrayList<>();
        for (JsonNode d : manifest.path("documents")) {
            Map<String, String> facts = new LinkedHashMap<>();
            for (JsonNode f : d.path("facts")) {
                facts.put(f.path("key").asString(), f.path("value").asString());
            }
            docs.add(new Doc(d.path("docId").asString(), d.path("version").asInt(), d.path("type").asString(),
                    d.path("title").asString(), facts));
        }
        Doc purchase = docs.stream()
                .filter(d -> d.docId().startsWith("contract-purchase-") && d.version() > 1)
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "The manifest has no revised purchase contract; run doc-datagen with --revise 1 or more"));
        Doc policy = docs.stream().filter(d -> d.docId().startsWith("policy-cold-chain-")).findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "The manifest has no cold-chain policy; run doc-datagen with --policies 1 or more"));
        // Ask by the contract's own name, without the revision mark: the reader does not know there is a v2.
        String contract = "《" + REVISION_SUFFIX.matcher(purchase.title()).replaceFirst("") + "》";
        String rules = "《" + policy.title() + "》";

        Question price = new Question(contract + "现在的单价是多少？", List.of(purchase.key()),
                List.of(number(purchase.fact("unit_price"))), true);
        Question conflict = new Question("运输途中出现超温时，" + contract + "允许单次超温持续多久？" + rules
                + "规定连续超温多久告警？两者一样吗？", List.of(purchase.key(), policy.key()),
                List.of(number(purchase.fact("temperature_excursion")), number(policy.fact("max_alarm_minutes"))),
                true);
        Question refusal = new Question(contract + "约定的货物运输保险由哪家保险公司承保？", List.of(), List.of(),
                false);
        return new Story(List.copyOf(docs), purchase, policy, price, conflict, refusal);
    }

    /** Latest version of every document: the ones knowledge indexes (ADR-0016). */
    List<Doc> latest() {
        Map<String, Doc> latest = new LinkedHashMap<>();
        for (Doc d : documents) {
            latest.merge(d.docId(), d, (a, b) -> a.version() >= b.version() ? a : b);
        }
        return List.copyOf(latest.values());
    }

    Optional<Doc> previous(Doc doc) {
        return documents.stream().filter(d -> d.docId().equals(doc.docId()) && d.version() == doc.version() - 1)
                .findFirst();
    }

    /** "75790 元/吨" -> "75790". */
    static String number(String value) {
        Matcher m = LEADING_NUMBER.matcher(value);
        if (!m.find()) {
            throw new IllegalArgumentException("No figure at the start of \"" + value + "\"");
        }
        return m.group(1);
    }
}
