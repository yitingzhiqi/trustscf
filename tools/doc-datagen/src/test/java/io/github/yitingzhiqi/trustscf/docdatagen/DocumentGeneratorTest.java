package io.github.yitingzhiqi.trustscf.docdatagen;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import org.junit.jupiter.api.Test;

class DocumentGeneratorTest {

    private static final LocalDate DATE = LocalDate.of(2026, 12, 9);

    @Test
    void sameSeedGivesTheSameDocuments() {
        assertThat(new DocumentGenerator(7, DATE).generate(2, 1)).isEqualTo(new DocumentGenerator(7, DATE).generate(2, 1));
        assertThat(new DocumentGenerator(7, DATE).generate(2, 1)).isNotEqualTo(new DocumentGenerator(8, DATE).generate(2, 1));
    }

    @Test
    void generatesEachKindWithValidUniqueIdsAndStatesEveryFactItRecords() {
        List<GeneratedDocument> docs = new DocumentGenerator(42, DATE).generate(3, 2);

        assertThat(docs).hasSize(3 * 3 + 2 * 3);
        assertThat(new HashSet<>(docs.stream().map(GeneratedDocument::docId).toList())).hasSize(docs.size());
        assertThat(docs).allSatisfy(d -> {
            // Same rule as knowledge's DocumentIds: lower-case letters, digits and '-', at most 48.
            assertThat(d.docId()).matches("[a-z0-9][a-z0-9-]{0,47}");
            assertThat(d.type()).isIn("CONTRACT", "POLICY");
            assertThat(d.markdown()).startsWith("# " + d.title()).contains("合成数据");
            assertThat(d.facts()).isNotEmpty().allSatisfy(f ->
                    assertThat(d.markdown()).contains(f.label() + "：" + f.value()));
        });
        assertThat(docs.stream().filter(d -> d.type().equals("CONTRACT"))).hasSize(9);
    }

    @Test
    void aRevisionChangesExactlyOneFactAndSaysSo() {
        var generator = new DocumentGenerator(42, DATE);
        GeneratedDocument original = generator.generate(1, 0).getFirst();
        GeneratedDocument revised = generator.revise(original);

        assertThat(revised.docId()).isEqualTo(original.docId());
        assertThat(revised.version()).isEqualTo(2);
        assertThat(revised.markdown()).isNotEqualTo(original.markdown()).contains("修订说明");
        int changed = 0;
        for (int i = 0; i < original.facts().size(); i++) {
            Fact before = original.facts().get(i);
            Fact after = revised.facts().get(i);
            if (!before.equals(after)) {
                changed++;
                assertThat(revised.markdown()).contains(after.label() + "：" + after.value());
                assertThat(revised.markdown()).doesNotContain("- " + before.label() + "：" + before.value() + "\n");
            }
        }
        assertThat(changed).isEqualTo(1);
    }
}
