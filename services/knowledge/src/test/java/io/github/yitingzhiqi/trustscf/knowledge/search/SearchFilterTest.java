package io.github.yitingzhiqi.trustscf.knowledge.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class SearchFilterTest {

    @Test
    void nullDocIdsMeanAll() {
        assertThat(new SearchFilter(null, null).docIds()).isEmpty();
    }

    @Test
    void docIdsThatCouldBreakAFilterExpressionAreRejected() {
        for (String bad : List.of("a\" or doc_id != \"", "A", "a b", "", "x".repeat(49), "a]")) {
            assertThatThrownBy(() -> new SearchFilter(null, List.of(bad)))
                    .as(bad).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void aNullDocIdIsAValidationErrorNotANullPointer() {
        assertThatThrownBy(() -> new SearchFilter(null, Arrays.asList("a", null)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void atMostTwentyDocIds() {
        List<String> ids = IntStream.range(0, SearchFilter.MAX_DOC_IDS).mapToObj(i -> "d" + i).toList();
        assertThat(new SearchFilter(DocumentType.CONTRACT, ids).docIds()).hasSize(20);
        List<String> more = new ArrayList<>(ids);
        more.add("d99");
        assertThatThrownBy(() -> new SearchFilter(null, more)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void docIdsAreCopied() {
        List<String> ids = new ArrayList<>(List.of("a"));
        SearchFilter filter = new SearchFilter(null, ids);
        ids.add("b");
        assertThat(filter.docIds()).containsExactly("a");
    }
}
