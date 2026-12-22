package io.github.yitingzhiqi.trustscf.rageval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.rageval.EvalQuestion.Category;
import io.github.yitingzhiqi.trustscf.rageval.EvalQuestion.DocRef;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class QuestionSetBuilderTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** doc-datagen's default output (seed 42, two contracts per kind, one policy per kind, one revision). */
    private static JsonNode defaultManifest() throws IOException {
        try (InputStream in = QuestionSetBuilderTest.class.getResourceAsStream("/manifest-seed42.json")) {
            return JSON.readTree(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private static List<EvalQuestion> defaultSet() throws IOException {
        return QuestionSetBuilder.build(defaultManifest(), QuestionSetBuilder.defaultUnanswerable());
    }

    @Test
    void defaultDataGivesAtLeastFiftyQuestionsOfEveryCategory() throws IOException {
        List<EvalQuestion> set = defaultSet();

        Map<Category, Long> perCategory = set.stream()
                .collect(Collectors.groupingBy(EvalQuestion::category, Collectors.counting()));
        assertThat(set).hasSizeGreaterThanOrEqualTo(50);
        assertThat(perCategory).containsEntry(Category.FACT, 70L).containsEntry(Category.REVISION, 2L)
                .containsEntry(Category.CROSS, 3L).containsEntry(Category.UNANSWERABLE, 15L);
        assertThat(set).extracting(EvalQuestion::id).doesNotHaveDuplicates();
    }

    @Test
    void sameManifestGivesTheSameSet() throws IOException {
        assertThat(defaultSet()).isEqualTo(defaultSet());
    }

    @Test
    void questionsNameDocumentsByTheirPartiesNotTheirTitleAndDoNotGiveAwayTheAnswer() throws IOException {
        for (EvalQuestion q : defaultSet()) {
            if (q.category() == Category.FACT && q.id().startsWith("fact:contract-")) {
                assertThat(q.question()).as(q.id()).doesNotContain("第 1 号").doesNotContain("第 2 号");
            }
            if (q.answerable()) {
                assertThat(q.matchers()).as(q.id()).isNotEmpty();
                if (q.id().endsWith(":recourse")) {
                    continue; // a choice question names both options on purpose
                }
                for (String m : q.matchers()) {
                    if (q.category() != Category.CROSS) {
                        assertThat(AnswerMatcher.matches(q.question(), List.of(m))).as(q.id() + " leaks " + m)
                                .isFalse();
                    }
                }
            }
        }
    }

    @Test
    void revisedFactsAreAskedAgainstTheLatestVersionAndForTheValueBefore() throws IOException {
        List<EvalQuestion> set = defaultSet();

        EvalQuestion now = byId(set, "revision:contract-purchase-0001:unit_price");
        assertThat(now.expectedDocs()).containsExactly(new DocRef("contract-purchase-0001", 2));
        assertThat(now.matchers()).containsExactly("75790元/吨");
        EvalQuestion before = byId(set, "revision:contract-purchase-0001:unit_price:before");
        assertThat(before.matchers()).containsExactly("68900元/吨");
        assertThat(before.question()).contains("修订之前").contains("青禾果业有限公司");
        // Unchanged facts of the revised document are ordinary FACT questions on version 2.
        assertThat(byId(set, "fact:contract-purchase-0001:quantity").expectedDocs())
                .containsExactly(new DocRef("contract-purchase-0001", 2));
    }

    @Test
    void crossQuestionsExpectTheDocumentWithTheLargestValue() throws IOException {
        List<EvalQuestion> set = defaultSet();

        EvalQuestion rate = byId(set, "cross:contract-factoring:financing_rate");
        assertThat(rate.matchers()).containsExactly("8.64%", "白鹭新商业保理有限公司");
        assertThat(rate.expectedDocs()).hasSize(2);
        assertThat(rate.expectedAnswer()).contains("白鹭新商业保理有限公司").contains("8.64%").contains("8.26%");
        assertThat(byId(set, "cross:contract-purchase:quantity").matchers()).containsExactly("芒果");
        assertThat(byId(set, "cross:contract-warehousing:storage_fee").matchers())
                .containsExactly("北辰新冷链物流有限公司");
    }

    @Test
    void sentenceValuesAreCheckedByKeyPhrases() throws IOException {
        List<EvalQuestion> set = defaultSet();

        assertThat(byId(set, "fact:policy-financing-0001:min_confirmed").matchers()).containsExactly("确权", "上链");
        assertThat(byId(set, "fact:contract-purchase-0002:goods").matchers()).containsExactly("越南", "蓝莓");
        assertThat(byId(set, "fact:contract-purchase-0002:delivery_days").matchers()).containsExactly("24日");
    }

    @Test
    void severalPoliciesOfOneKindFallBackToTheTitleAndATieAsksNoCrossQuestion() {
        JsonNode manifest = JSON.readTree("""
                {"documents":[
                 {"docId":"policy-cold-chain-0001","version":1,"title":"规定甲","facts":[
                   {"key":"retention_years","label":"温度记录保存期限","value":"4 年","section":"s"}]},
                 {"docId":"policy-cold-chain-0002","version":1,"title":"规定乙","facts":[
                   {"key":"retention_years","label":"温度记录保存期限","value":"3 年","section":"s"}]},
                 {"docId":"contract-factoring-0001","version":1,"title":"甲","facts":[
                   {"key":"financing_rate","label":"年化融资利率","value":"8%","section":"s"},
                   {"key":"factor","label":"保理商","value":"甲保理","section":"s"},
                   {"key":"seller","label":"卖方","value":"甲卖方","section":"s"}]},
                 {"docId":"contract-factoring-0002","version":1,"title":"乙","facts":[
                   {"key":"financing_rate","label":"年化融资利率","value":"8%","section":"s"},
                   {"key":"factor","label":"保理商","value":"乙保理","section":"s"},
                   {"key":"seller","label":"卖方","value":"乙卖方","section":"s"}]}]}
                """);

        List<EvalQuestion> set = QuestionSetBuilder.build(manifest, List.of());

        assertThat(byId(set, "fact:policy-cold-chain-0002:retention_years").question()).startsWith("规定乙");
        assertThat(set).noneMatch(q -> q.category() == Category.CROSS);
    }

    @Test
    void usesTheVersionKnowledgeAssignedWhenTheManifestRecordsIt() {
        JsonNode manifest = JSON.readTree("""
                {"documents":[{"docId":"policy-cold-chain-0001","version":1,"knowledgeVersion":3,"title":"t",
                  "facts":[{"key":"retention_years","label":"温度记录保存期限","value":"4 年","section":"s"}]}]}
                """);

        assertThat(QuestionSetBuilder.build(manifest, List.of()).getFirst().expectedDocs())
                .containsExactly(new DocRef("policy-cold-chain-0001", 3));
    }

    @Test
    void anEmptyManifestIsRejected() {
        assertThatThrownBy(() -> QuestionSetBuilder.build(JSON.readTree("{\"documents\":[]}"), List.of()))
                .hasMessageContaining("no documents");
    }

    @Test
    void bundledUnanswerableQuestionsSkipComments() {
        assertThat(QuestionSetBuilder.defaultUnanswerable()).hasSize(15).noneMatch(q -> q.startsWith("#"));
    }

    private static EvalQuestion byId(List<EvalQuestion> set, String id) {
        return set.stream().filter(q -> q.id().equals(id)).findFirst().orElseThrow(() -> new AssertionError(id));
    }

    @Test
    void hardQuestionsBindToTheLatestVersionsOfTheDefaultData() throws IOException {
        List<EvalQuestion> hard = QuestionSetBuilder.hard(defaultManifest(), QuestionSetBuilder.defaultHard());

        Map<Category, Long> perCategory = hard.stream()
                .collect(Collectors.groupingBy(EvalQuestion::category, Collectors.counting()));
        assertThat(perCategory).containsOnly(Map.entry(Category.COLLOQUIAL, 9L), Map.entry(Category.MULTI_HOP, 9L),
                Map.entry(Category.COMPARE, 7L), Map.entry(Category.NEAR_MISS, 5L));
        assertThat(hard).extracting(EvalQuestion::id).doesNotHaveDuplicates();
        for (EvalQuestion q : hard) {
            assertThat(q.category().hard()).isTrue();
            if (!q.answerable()) {
                assertThat(q.evidence()).as(q.id()).isEmpty();
                continue;
            }
            // The reference must pass its own rule, or a right answer could never score.
            assertThat(AnswerMatcher.matches(q.expectedAnswer(), q.matchers())).as(q.id()).isTrue();
            assertThat(q.evidence()).as(q.id()).hasSizeGreaterThanOrEqualTo(q.category() == Category.COLLOQUIAL ? 1 : 2);
            // Everyday wording: no question repeats the label of the fact it asks about.
            if (q.category() == Category.COLLOQUIAL) {
                String label = q.evidence().getFirst().text().split("：")[0];
                assertThat(q.question()).as(q.id()).doesNotContain(label);
            }
        }
        assertThat(byId(hard, "compare:unit-price-after-revision").expectedDocs())
                .containsExactly(new DocRef("contract-purchase-0001", 2), new DocRef("contract-purchase-0002", 1));
    }

    @Test
    void hardQuestionsAreLeftOutWhenTheDataIsNotTheirs() throws IOException {
        String json = JSON.writeValueAsString(defaultManifest());

        assertThat(QuestionSetBuilder.hard(JSON.readTree(json.replace("210 天", "180 天")),
                QuestionSetBuilder.defaultHard())).isEmpty();
        assertThat(QuestionSetBuilder.hard(JSON.readTree(json.replace("policy-financing-0001", "policy-financing-0009")),
                QuestionSetBuilder.defaultHard())).isEmpty();
    }
}
