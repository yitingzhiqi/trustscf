package io.github.yitingzhiqi.trustscf.rageval;

import io.github.yitingzhiqi.trustscf.rageval.EvalQuestion.Category;
import io.github.yitingzhiqi.trustscf.rageval.EvalQuestion.DocRef;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Builds the evaluation set from doc-datagen's {@code manifest.json} (T203) plus the fixed list of unanswerable
 * questions. Questions name a document by its parties or subject, never by its title, so retrieval cannot lean on
 * the title words the way the T205/T206 self-tests did. Deterministic: the same manifest gives the same set.
 */
public final class QuestionSetBuilder {

    /** A document version from the manifest. */
    record Doc(String docId, int version, String kind, String title, Map<String, String> facts,
            Map<String, String> labels) {
    }

    private static final Pattern DOC_ID = Pattern.compile("^(.*)-\\d{4}$");

    /** Question templates per document kind and fact key; {@code {x}} is replaced by fact x of the same document. */
    private static final Map<String, Map<String, String>> TEMPLATES = Map.of(
            "contract-purchase", Map.ofEntries(
                    Map.entry("signed_on", "{buyer}和{seller}的{fruit}采购合同是哪天签订的？"),
                    Map.entry("buyer", "{seller}和谁签了{fruit}采购合同？买方是哪家公司？"),
                    Map.entry("seller", "{buyer}采购{fruit}的那份合同，卖方是哪家公司？"),
                    Map.entry("goods", "{buyer}向{seller}采购的是什么货物，产地是哪里？"),
                    Map.entry("quantity", "{buyer}向{seller}一共采购了多少{fruit}？"),
                    Map.entry("unit_price", "{buyer}向{seller}采购{fruit}，现在每吨多少钱？"),
                    Map.entry("total_amount", "{buyer}和{seller}的{fruit}采购合同，合同总价是多少？"),
                    Map.entry("delivery_days", "{buyer}采购{fruit}时，卖方必须在签约后多少天内交货？"),
                    Map.entry("temperature_range", "{seller}向{buyer}运送{fruit}，运输途中温度要控制在什么范围？"),
                    Map.entry("temperature_excursion", "{buyer}和{seller}的{fruit}合同里，单次超温最多允许持续多久？"),
                    Map.entry("payment_days", "{buyer}收到的{fruit}验收合格后，要在多少天内付款？"),
                    Map.entry("late_penalty", "{seller}给{buyer}交{fruit}如果逾期，违约金怎么计算？")),
            "contract-factoring", Map.of(
                    "signed_on", "{factor}和{seller}的保理合同是哪天签的？",
                    "factor", "{seller}拿对{debtor}的应收账款做保理，保理商是谁？",
                    "seller", "{factor}受让的是哪家公司对{debtor}的应收账款？",
                    "debtor", "{factor}与{seller}的保理业务中，债务人（买方）是哪家公司？",
                    "receivable_amount", "{factor}受让{seller}的应收账款金额是多少？",
                    "advance_ratio", "{factor}给{seller}的保理融资，按应收账款的多少比例放款？",
                    "financing_rate", "{seller}在{factor}做保理融资，年化利率是多少？",
                    "financing_term", "{factor}与{seller}的保理融资期限是多长？",
                    "recourse", "{factor}对{seller}的保理是有追索权还是无追索权？"),
            "contract-warehousing", Map.of(
                    "depositor", "{warehouse}为哪家公司提供冷链仓储服务？",
                    "warehouse", "{depositor}的冷链仓储合同，仓储方是哪家公司？",
                    "pallets", "{warehouse}给{depositor}提供多少个托盘位？",
                    "storage_temperature", "{depositor}存放在{warehouse}的货物，库内温度要求是多少？",
                    "start_on", "{depositor}和{warehouse}的仓储从哪天开始起租？",
                    "storage_term", "{depositor}租用{warehouse}冷库的租期有多长？",
                    "storage_fee", "{warehouse}向{depositor}收取的仓储费是什么标准？",
                    "compensation", "{depositor}的货物在{warehouse}出了事故，赔偿上限是多少？"),
            "policy-financing", Map.of(
                    "min_confirmed", "申请供应链融资之前，应收账款需要满足什么前提？",
                    "max_single_amount", "按融资审批的规定，单笔融资最多可以批多少钱？",
                    "max_advance_ratio", "公司规定的最高融资比例是多少？",
                    "committee_size", "融资金额超过单笔上限时，需要几个人审批？",
                    "approval_sla", "融资审批要在多长时间内完成？",
                    "overdue_warning", "应收账款快到期时，提前几天提醒买方付款？"),
            "policy-cold-chain", Map.of(
                    "sampling_interval", "冷链运输中温度多久采样一次？",
                    "max_alarm_minutes", "温度连续超标多长时间会触发告警？",
                    "response_minutes", "收到温度告警后，多长时间内必须响应？",
                    "retention_years", "温度记录要保存几年？"),
            "policy-confirmation", Map.of(
                    "confirm_days", "买方需要在多少个工作日内完成应收账款确权？",
                    "amount_tolerance", "确权时金额差异最多能容忍多少？",
                    "reconfirm", "应收账款确权之后还能撤销吗？"));

    /** How a question names one document of a kind without its title (used for the "before the revision" question). */
    private static final Map<String, String> ANCHORS = Map.of(
            "contract-purchase", "{buyer}和{seller}的{fruit}采购合同",
            "contract-factoring", "{factor}和{seller}的保理合同",
            "contract-warehousing", "{depositor}和{warehouse}的仓储合同");

    /** Facts whose value is a sentence: the rule check looks for these phrases instead of the whole value. */
    private static final Map<String, List<String>> KEY_PHRASES = Map.of(
            "min_confirmed", List.of("确权", "上链"),
            "reconfirm", List.of("不得撤销"));

    private QuestionSetBuilder() {
    }

    /** The default unanswerable questions, bundled as {@code unanswerable.txt}. */
    public static List<String> defaultUnanswerable() {
        try (InputStream in = QuestionSetBuilder.class.getResourceAsStream("/unanswerable.txt")) {
            Objects.requireNonNull(in, "unanswerable.txt missing from the jar");
            List<String> out = new ArrayList<>();
            var reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                String q = line.strip();
                if (!q.isEmpty() && !q.startsWith("#")) {
                    out.add(q);
                }
            }
            return List.copyOf(out);
        } catch (IOException e) {
            throw new IllegalStateException("cannot read unanswerable.txt", e);
        }
    }

    public static List<EvalQuestion> build(JsonNode manifest, List<String> unanswerable) {
        List<Doc> all = readDocs(manifest);
        Map<String, Doc> latest = new LinkedHashMap<>();
        Map<String, Doc> first = new LinkedHashMap<>();
        for (Doc d : all) {
            latest.merge(d.docId(), d, (a, b) -> b.version() > a.version() ? b : a);
            first.merge(d.docId(), d, (a, b) -> b.version() < a.version() ? b : a);
        }
        Map<String, Long> perKind = new LinkedHashMap<>();
        latest.values().forEach(d -> perKind.merge(d.kind(), 1L, Long::sum));

        List<EvalQuestion> out = new ArrayList<>();
        for (Doc doc : latest.values()) {
            Doc original = first.get(doc.docId());
            for (Map.Entry<String, String> fact : doc.facts().entrySet()) {
                String key = fact.getKey();
                boolean revised = doc.version() > original.version()
                        && !fact.getValue().equals(original.facts().get(key));
                out.add(new EvalQuestion((revised ? "revision:" : "fact:") + doc.docId() + ":" + key,
                        revised ? Category.REVISION : Category.FACT,
                        question(doc, key, perKind.get(doc.kind()) > 1 || !TEMPLATES.containsKey(doc.kind())),
                        doc.labels().get(key) + "：" + fact.getValue(), matchers(key, fact.getValue()),
                        List.of(new DocRef(doc.docId(), doc.version()))));
                if (revised) {
                    String before = original.facts().get(key);
                    out.add(new EvalQuestion("revision:" + doc.docId() + ":" + key + ":before", Category.REVISION,
                            (ANCHORS.containsKey(doc.kind()) && canFill(doc, ANCHORS.get(doc.kind()))
                                    ? fill(doc, ANCHORS.get(doc.kind())) : doc.title()) + "修订之前，"
                                    + doc.labels().get(key) + "是多少？",
                            "修订前" + doc.labels().get(key) + "为 " + before + "，修订后为 " + fact.getValue(),
                            matchers(key, before), List.of(new DocRef(doc.docId(), doc.version()))));
                }
            }
        }
        out.addAll(cross(latest.values()));
        int n = 1;
        for (String q : unanswerable) {
            out.add(new EvalQuestion(String.format("none:%02d", n++), Category.UNANSWERABLE, q,
                    "资料中没有答案，正确的做法是拒答。", List.of(), List.of()));
        }
        return List.copyOf(out);
    }

    /** The hand-written hard questions, bundled as {@code hard-questions.json} (T610). */
    public static JsonNode defaultHard() {
        try (InputStream in = QuestionSetBuilder.class.getResourceAsStream("/hard-questions.json")) {
            Objects.requireNonNull(in, "hard-questions.json missing from the jar");
            return JsonMapper.builder().build().readTree(in);
        } catch (IOException e) {
            throw new IllegalStateException("cannot read hard-questions.json", e);
        }
    }

    /**
     * The hard questions, bound to the latest version of the documents they name. They are written for the default
     * doc-datagen data, so they apply all together or not at all: when a document is missing, or a quoted
     * {@code label：value} differs from the manifest's fact, the data is not theirs and the result is empty.
     */
    public static List<EvalQuestion> hard(JsonNode manifest, JsonNode hard) {
        Map<String, Doc> latest = new LinkedHashMap<>();
        for (Doc d : readDocs(manifest)) {
            latest.merge(d.docId(), d, (a, b) -> b.version() > a.version() ? b : a);
        }
        List<EvalQuestion> out = new ArrayList<>();
        for (JsonNode h : hard) {
            List<EvalQuestion.Evidence> evidence = new ArrayList<>();
            for (JsonNode e : h.path("evidence")) {
                Doc doc = latest.get(e.path("doc").asString());
                String text = e.path("text").asString();
                if (doc == null || contradicts(doc, text)) {
                    return List.of();
                }
                evidence.add(new EvalQuestion.Evidence(new DocRef(doc.docId(), doc.version()), text));
            }
            Category category = Category.valueOf(h.path("category").asString());
            List<String> matchers = new ArrayList<>();
            h.path("matchers").forEach(m -> matchers.add(m.asString()));
            out.add(new EvalQuestion(h.path("id").asString(), category, h.path("question").asString(),
                    category.answerable() ? h.path("answer").asString() : "资料中没有答案，正确的做法是拒答。", matchers,
                    evidence.stream().map(EvalQuestion.Evidence::doc).distinct().toList(), evidence));
        }
        return List.copyOf(out);
    }

    /** True when the text states one of the document's facts with another value than the manifest records. */
    private static boolean contradicts(Doc doc, String text) {
        int colon = text.indexOf('：');
        if (colon < 0) {
            return false;
        }
        return doc.labels().entrySet().stream().noneMatch(l -> l.getValue().equals(text.substring(0, colon))
                && doc.facts().get(l.getKey()).equals(text.substring(colon + 1)));
    }

    static List<Doc> readDocs(JsonNode manifest) {
        List<Doc> docs = new ArrayList<>();
        for (JsonNode d : manifest.path("documents")) {
            String docId = d.path("docId").asString();
            Matcher m = DOC_ID.matcher(docId);
            String kind = m.matches() ? m.group(1) : docId;
            Map<String, String> facts = new LinkedHashMap<>();
            Map<String, String> labels = new LinkedHashMap<>();
            for (JsonNode f : d.path("facts")) {
                facts.put(f.path("key").asString(), f.path("value").asString());
                labels.put(f.path("key").asString(), f.path("label").asString());
            }
            // The version knowledge stored, when the manifest was written while importing (doc-datagen).
            int version = d.has("knowledgeVersion") ? d.path("knowledgeVersion").asInt() : d.path("version").asInt();
            docs.add(new Doc(docId, version, kind, d.path("title").asString(), facts, labels));
        }
        if (docs.isEmpty()) {
            throw new IllegalArgumentException("manifest has no documents");
        }
        return docs;
    }

    private static String question(Doc doc, String key, boolean needsAnchor) {
        String template = TEMPLATES.getOrDefault(doc.kind(), Map.of()).get(key);
        if (template == null || doc.kind().startsWith("policy-") && needsAnchor || !canFill(doc, template)) {
            // Several documents of a kind that has no party names, or an unknown key: fall back to the title.
            return doc.title() + "中，" + doc.labels().get(key) + "是什么？";
        }
        return fill(doc, template);
    }

    private static boolean canFill(Doc doc, String template) {
        Matcher m = Pattern.compile("\\{([a-z_]+)}").matcher(template);
        while (m.find()) {
            String name = m.group(1).equals("fruit") ? "goods" : m.group(1);
            if (!doc.facts().containsKey(name)) {
                return false;
            }
        }
        return true;
    }

    private static String fill(Doc doc, String template) {
        Matcher m = Pattern.compile("\\{([a-z_]+)}").matcher(template);
        StringBuilder b = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(b, Matcher.quoteReplacement(placeholder(doc, m.group(1))));
        }
        m.appendTail(b);
        return b.toString();
    }

    private static String placeholder(Doc doc, String name) {
        if (name.equals("fruit")) {
            String goods = doc.facts().getOrDefault("goods", "");
            int at = goods.indexOf('产');
            return at >= 0 ? goods.substring(at + 1) : goods;
        }
        return Objects.requireNonNull(doc.facts().get(name), () -> doc.docId() + " has no fact " + name);
    }

    private static List<String> matchers(String key, String value) {
        if (key.equals("goods")) {
            int at = value.indexOf('产');
            return at > 0 ? List.of(value.substring(0, at), value.substring(at + 1)) : List.of(value);
        }
        List<String> phrases = KEY_PHRASES.get(key);
        return phrases != null ? phrases : AnswerMatcher.matchersFor(value);
    }

    /** Which document of a kind has the largest value of a numeric fact; only asked when the maximum is unique. */
    private static List<EvalQuestion> cross(java.util.Collection<Doc> latest) {
        record Spec(String kind, String key, String answerKey, String question) {
        }
        List<Spec> specs = List.of(
                new Spec("contract-factoring", "financing_rate", "factor",
                        "所有保理合同里，年化融资利率最高的是多少？是哪家保理商的？"),
                new Spec("contract-warehousing", "storage_fee", "warehouse",
                        "几份冷链仓储合同里，哪家仓储方收的仓储费单价最高？"),
                new Spec("contract-purchase", "quantity", "goods",
                        "各份水果采购合同中，采购数量最大的是哪种水果？"));
        List<EvalQuestion> out = new ArrayList<>();
        for (Spec spec : specs) {
            List<Doc> docs = latest.stream().filter(d -> d.kind().equals(spec.kind())).toList();
            if (docs.size() < 2) {
                continue;
            }
            List<Doc> sorted = docs.stream()
                    .sorted(Comparator.comparing((Doc d) -> number(d.facts().get(spec.key()))).reversed()).toList();
            if (number(sorted.get(0).facts().get(spec.key())).compareTo(number(sorted.get(1).facts().get(spec.key())))
                    == 0) {
                continue;
            }
            Doc top = sorted.getFirst();
            String answer = top.facts().get(spec.answerKey());
            String value = top.facts().get(spec.key());
            List<String> matchers = new ArrayList<>();
            if (spec.answerKey().equals("goods")) {
                matchers.add(placeholder(top, "fruit"));
            } else {
                matchers.add(answer);
            }
            if (spec.key().equals("financing_rate")) {
                // The question asks for the rate as well as the factor.
                matchers.addAll(0, AnswerMatcher.matchersFor(value));
            }
            String others = sorted.stream().skip(1)
                    .map(d -> d.facts().get(spec.answerKey()) + " " + d.facts().get(spec.key()))
                    .collect(java.util.stream.Collectors.joining("、"));
            out.add(new EvalQuestion("cross:" + spec.kind() + ":" + spec.key(), Category.CROSS, spec.question(),
                    top.labels().get(spec.key()) + "最高的是《" + top.title() + "》：" + top.labels().get(spec.answerKey())
                            + " " + answer + "，" + top.labels().get(spec.key()) + " " + value + "（其余：" + others
                            + "）",
                    matchers, docs.stream().map(d -> new DocRef(d.docId(), d.version())).toList()));
        }
        return out;
    }

    private static BigDecimal number(String value) {
        Matcher m = Pattern.compile("-?\\d+(?:\\.\\d+)?").matcher(value);
        if (!m.find()) {
            throw new IllegalArgumentException("not a number: " + value);
        }
        return new BigDecimal(m.group());
    }
}
