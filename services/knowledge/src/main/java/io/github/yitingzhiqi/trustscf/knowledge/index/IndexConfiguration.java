package io.github.yitingzhiqi.trustscf.knowledge.index;

import io.github.yitingzhiqi.trustscf.common.ai.ModelClient;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentRepository;
import io.github.yitingzhiqi.trustscf.knowledge.storage.ObjectStore;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
class IndexConfiguration {

    /** Vector sizes text-embedding-v4 accepts (ADR-0014). */
    private static final Set<Integer> DIMENSIONS = Set.of(2048, 1536, 1024, 768, 512, 256, 128, 64);

    /** Both clients are shared by all generations; only the collection and index names differ. */
    @Bean
    IndexStores indexStores(IndexProperties properties) {
        RestClient milvus = milvusClient(properties.milvus());
        RestClient elasticsearch = elasticsearchClient(properties.elasticsearch());
        JsonMapper json = JsonMapper.builder().build();
        return new IndexStores(g -> new IndexStores.Stores(
                new MilvusChunkStore(milvus, g.vectorCollection(), g.spec().dimensions()),
                g.backupVectorCollection() == null ? null
                        : new MilvusChunkStore(milvus, g.backupVectorCollection(), g.spec().dimensions()),
                new ElasticsearchChunkStore(elasticsearch, json, g.keywordIndex())));
    }

    @Bean
    ModelPauses modelPauses(IndexProperties properties, Clock clock) {
        return new ModelPauses(properties.embedding().pauseAfterFailure(), clock);
    }

    private static RestClient milvusClient(IndexProperties.Milvus milvus) {
        require(milvus.url(), "trustscf.knowledge.index.milvus.url (MILVUS_URL), e.g. http://milvus:19530");
        RestClient.Builder builder = RestClient.builder().baseUrl(milvus.url())
                .requestFactory(requestFactory(milvus.connectTimeout(), milvus.readTimeout()));
        if (milvus.token() != null && !milvus.token().isBlank()) {
            builder.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + milvus.token());
        }
        return builder.build();
    }

    private static RestClient elasticsearchClient(IndexProperties.Elasticsearch es) {
        require(es.url(), "trustscf.knowledge.index.elasticsearch.url (ELASTICSEARCH_URL), e.g. http://elasticsearch:9200");
        RestClient.Builder builder = RestClient.builder().baseUrl(es.url())
                .requestFactory(requestFactory(es.connectTimeout(), es.readTimeout()));
        if (es.password() != null && !es.password().isEmpty()) {
            builder.defaultHeaders(h -> h.setBasicAuth(es.username(), es.password()));
        }
        return builder.build();
    }

    @Bean
    IndexGenerations indexGenerations(IndexGenerationRepository generations, IndexRepository index,
            IndexStores stores, IndexProperties properties, Clock clock, TransactionOperations transactions) {
        int dimensions = properties.embedding().dimensions();
        if (!DIMENSIONS.contains(dimensions)) {
            throw new IllegalStateException("trustscf.knowledge.index.embedding.dimensions must be one of " + DIMENSIONS);
        }
        // Fails at startup, not at the next rebuild, when the chunk settings or the models make no sense.
        IndexSpec.configured(properties).chunker();
        return new IndexGenerations(generations, index, stores, properties, clock, transactions);
    }

    @Bean
    IndexDispatcher indexDispatcher(IndexRepository index, DocumentRepository versions, ObjectStore originals,
            ModelClient model, IndexGenerationRepository generations, IndexProperties properties, Clock clock,
            TransactionOperations transactions, ModelPauses pauses) {
        IndexProperties.Dispatch d = properties.dispatch();
        if (properties.milvus().readTimeout().compareTo(d.lease()) >= 0
                || properties.elasticsearch().readTimeout().compareTo(d.lease()) >= 0) {
            throw new IllegalStateException("index store read timeouts must be shorter than trustscf.knowledge.index.dispatch.lease");
        }
        return new IndexDispatcher(index, versions, originals, model, generations, properties.embedding().sliceSize(),
                d.lease(), d.initialBackoff(), d.maxBackoff(), clock, transactions, pauses);
    }

    private static JdkClientHttpRequestFactory requestFactory(Duration connectTimeout, Duration readTimeout) {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(connectTimeout).build());
        factory.setReadTimeout(readTimeout);
        return factory;
    }

    private static void require(String value, String what) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(what + " is required");
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    @ConditionalOnProperty(name = "trustscf.knowledge.index.dispatch.enabled", havingValue = "true",
            matchIfMissing = true)
    static class SchedulingConfiguration {

        @Bean
        IndexScheduler indexScheduler(IndexDispatcher dispatcher, IndexGenerations generations, IndexStores stores,
                IndexProperties properties) {
            return new IndexScheduler(dispatcher, generations, stores::target, properties.dispatch().batchSize());
        }
    }
}
