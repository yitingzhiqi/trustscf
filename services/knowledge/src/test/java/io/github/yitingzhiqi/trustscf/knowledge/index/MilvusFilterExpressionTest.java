package io.github.yitingzhiqi.trustscf.knowledge.index;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentType;
import io.github.yitingzhiqi.trustscf.knowledge.search.SearchFilter;
import java.util.List;
import org.junit.jupiter.api.Test;

class MilvusFilterExpressionTest {

    @Test
    void buildsTheFilterFromTypeAndIds() {
        assertThat(MilvusChunkStore.filterExpression(SearchFilter.NONE)).isEmpty();
        assertThat(MilvusChunkStore.filterExpression(new SearchFilter(DocumentType.POLICY, null)))
                .isEqualTo("doc_type == \"POLICY\"");
        assertThat(MilvusChunkStore.filterExpression(new SearchFilter(DocumentType.CONTRACT, List.of("a-1", "b"))))
                .isEqualTo("doc_type == \"CONTRACT\" and doc_id in [\"a-1\", \"b\"]");
    }
}
