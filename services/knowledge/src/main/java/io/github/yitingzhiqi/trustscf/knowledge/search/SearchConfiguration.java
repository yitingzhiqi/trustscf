package io.github.yitingzhiqi.trustscf.knowledge.search;

import io.github.yitingzhiqi.trustscf.common.ai.ModelClient;
import io.github.yitingzhiqi.trustscf.knowledge.index.ElasticsearchChunkStore;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexProperties;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexRepository;
import io.github.yitingzhiqi.trustscf.knowledge.index.MilvusChunkStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class SearchConfiguration {

    /** Searches the same collection and index the indexer writes, with the same vector size. */
    @Bean
    HybridSearchService hybridSearchService(MilvusChunkStore milvus, ElasticsearchChunkStore elasticsearch,
            IndexRepository index, ModelClient model, SearchProperties search, IndexProperties indexProperties) {
        return new HybridSearchService(milvus, elasticsearch, index::indexedVersions, model, search,
                indexProperties.embedding().dimensions());
    }
}
