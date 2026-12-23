package io.github.yitingzhiqi.trustscf.knowledge.search;

import io.github.yitingzhiqi.trustscf.common.ai.ModelClient;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexGeneration;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexGenerations;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexRepository;
import io.github.yitingzhiqi.trustscf.knowledge.index.IndexStores;
import io.github.yitingzhiqi.trustscf.knowledge.index.ModelPauses;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class SearchConfiguration {

    /** Searches the stores of the active generation, with the models and vector size they were built with (ADR-0041). */
    @Bean
    HybridSearchService hybridSearchService(IndexGenerations generations, IndexStores stores, IndexRepository index,
            ModelClient model, SearchProperties search, ModelPauses pauses) {
        return new HybridSearchService(() -> {
            IndexGeneration active = generations.active();
            return new HybridSearchService.SearchIndex(active.id(), stores.vectors(active).stream()
                    .map(v -> new HybridSearchService.VectorRoute(v.side(), v.model(), v.store())).toList(),
                    stores.of(active).elasticsearch(),
                    docIds -> index.indexedVersions(active.id(), docIds), active.spec().dimensions());
        }, model, search, pauses);
    }
}
