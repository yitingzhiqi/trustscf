package io.github.yitingzhiqi.trustscf.knowledge.index;

import io.github.yitingzhiqi.trustscf.common.ai.ModelClient;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentRepository;
import io.github.yitingzhiqi.trustscf.knowledge.storage.ObjectStore;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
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

    @Bean
    MilvusChunkStore milvusChunkStore(IndexProperties properties) {
        IndexProperties.Milvus milvus = properties.milvus();
        require(milvus.url(), "trustscf.knowledge.index.milvus.url (MILVUS_URL), e.g. http://milvus:19530");
        RestClient.Builder builder = RestClient.builder().baseUrl(milvus.url())
                .requestFactory(requestFactory(milvus.connectTimeout(), milvus.readTimeout()));
        if (milvus.token() != null && !milvus.token().isBlank()) {
            builder.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + milvus.token());
        }
        return new MilvusChunkStore(builder.build(), properties.vectorCollectionName(),
                properties.embedding().dimensions());
    }

    @Bean
    ElasticsearchChunkStore elasticsearchChunkStore(IndexProperties properties) {
        IndexProperties.Elasticsearch es = properties.elasticsearch();
        require(es.url(), "trustscf.knowledge.index.elasticsearch.url (ELASTICSEARCH_URL), e.g. http://elasticsearch:9200");
        RestClient.Builder builder = RestClient.builder().baseUrl(es.url())
                .requestFactory(requestFactory(es.connectTimeout(), es.readTimeout()));
        if (es.password() != null && !es.password().isEmpty()) {
            builder.defaultHeaders(h -> h.setBasicAuth(es.username(), es.password()));
        }
        return new ElasticsearchChunkStore(builder.build(), JsonMapper.builder().build(),
                properties.keywordIndexName());
    }

    @Bean
    MarkdownChunker markdownChunker(IndexProperties properties) {
        IndexProperties.Chunking c = properties.chunking();
        return new MarkdownChunker(c.maxChars(), c.overlapChars(), c.leadChars());
    }

    @Bean
    IndexDispatcher indexDispatcher(IndexRepository index, DocumentRepository versions, ObjectStore originals,
            ModelClient model, MilvusChunkStore milvus, ElasticsearchChunkStore elasticsearch,
            MarkdownChunker chunker, IndexProperties properties, Clock clock,
            TransactionOperations transactions) {
        int dimensions = properties.embedding().dimensions();
        if (!DIMENSIONS.contains(dimensions)) {
            throw new IllegalStateException("trustscf.knowledge.index.embedding.dimensions must be one of " + DIMENSIONS);
        }
        IndexProperties.Dispatch d = properties.dispatch();
        if (properties.milvus().readTimeout().compareTo(d.lease()) >= 0
                || properties.elasticsearch().readTimeout().compareTo(d.lease()) >= 0) {
            throw new IllegalStateException("index store read timeouts must be shorter than trustscf.knowledge.index.dispatch.lease");
        }
        return new IndexDispatcher(index, versions, originals, model, List.of(milvus, elasticsearch), chunker,
                dimensions, properties.embedding().sliceSize(), d.lease(), d.initialBackoff(), d.maxBackoff(), clock,
                transactions);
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
        IndexScheduler indexScheduler(IndexDispatcher dispatcher, IndexProperties properties) {
            return new IndexScheduler(dispatcher, properties.dispatch().batchSize());
        }
    }
}
