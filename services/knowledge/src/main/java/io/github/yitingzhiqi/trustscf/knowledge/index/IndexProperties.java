package io.github.yitingzhiqi.trustscf.knowledge.index;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Settings under {@code trustscf.knowledge.index} (T204, ADR-0016). The Elasticsearch password and the Milvus
 * token come from the environment only and are never printed: the {@code toString()} of their records leaves
 * them out.
 *
 * @param env environment prefix of the index and collection names ({@code TRUSTSCF_ENV}), so that development
 *            and CI can share one Elasticsearch and one Milvus without touching each other's data
 * @param dropGrace how long the stores of a dropped generation stay after the request (ADR-0041); must be longer than
 *                  a search uses the stores, which the store read timeouts and the vector timeout bound
 */
@ConfigurationProperties("trustscf.knowledge.index")
public record IndexProperties(@DefaultValue("dev") String env, @DefaultValue Chunking chunking,
        @DefaultValue Embedding embedding, @DefaultValue Milvus milvus, @DefaultValue Elasticsearch elasticsearch,
        @DefaultValue Dispatch dispatch, @DefaultValue("2m") Duration dropGrace) {

    /**
     * Elasticsearch index of the first generation: {@code <env>-trustscf-kn-chunks}. Later generations append
     * {@code -g<n>} (ADR-0041).
     */
    public String keywordIndexName() {
        return env + "-trustscf-kn-chunks";
    }

    /**
     * Milvus collection of the first generation: {@code <env>_trustscf_kn_chunks_<dimensions>}. Later generations
     * append {@code _g<n>} (ADR-0041).
     */
    public String vectorCollectionName() {
        return env.replace('-', '_') + "_trustscf_kn_chunks_" + embedding.dimensions();
    }

    /**
     * @param maxChars longest chunk in characters
     * @param overlapChars characters a chunk repeats from the end of the previous one in the same section
     * @param leadChars length of the document opening (parties, number, scope) every chunk carries for
     *                  retrieval (T208, ADR-0019); 0 turns it off
     */
    public record Chunking(@DefaultValue("500") int maxChars, @DefaultValue("80") int overlapChars,
            @DefaultValue("200") int leadChars) {
    }

    /**
     * @param dimensions vector size requested from the embedding model. Like the chunk settings, a new value
     *                   takes effect with the next index rebuild; the running index keeps its own (ADR-0041)
     * @param sliceSize chunks embedded and written per step; the lease is renewed after each step
     * @param model embedding model, {@code <provider>/<model>}. Also takes effect with the next rebuild
     * @param backupModel a second vendor's model that fills its own collection and answers while the first one
     *                    fails (ADR-0047); empty for none. Every document is then embedded twice, and its text is
     *                    sent to both vendors
     * @param pauseAfterFailure how long a failing model is not asked while the other one works
     */
    public record Embedding(@DefaultValue("1024") int dimensions, @DefaultValue("20") int sliceSize,
            @DefaultValue("qwen/text-embedding-v4") String model, String backupModel,
            @DefaultValue("30s") Duration pauseAfterFailure) {
    }

    /**
     * Milvus RESTful API v2 (port 19530).
     *
     * @param url e.g. {@code http://milvus:19530} ({@code MILVUS_URL}); required
     * @param token {@code user:password} or an API key when Milvus authentication is on; empty when it is off
     */
    public record Milvus(String url, String token, @DefaultValue("2s") Duration connectTimeout,
            @DefaultValue("30s") Duration readTimeout) {

        @Override
        public String toString() {
            return "Milvus[url=" + url + ", token=" + (token == null || token.isEmpty() ? "<unset>" : "<set>") + "]";
        }
    }

    /**
     * Elasticsearch REST API (port 9200), basic authentication.
     *
     * @param url e.g. {@code http://elasticsearch:9200} ({@code ELASTICSEARCH_URL}); required
     * @param password {@code ELASTIC_PASSWORD}, the same variable the compose file starts Elasticsearch with
     */
    public record Elasticsearch(String url, @DefaultValue("elastic") String username, String password,
            @DefaultValue("2s") Duration connectTimeout, @DefaultValue("30s") Duration readTimeout) {

        @Override
        public String toString() {
            return "Elasticsearch[url=" + url + ", username=" + username + ", password="
                    + (password == null || password.isEmpty() ? "<unset>" : "<set>") + "]";
        }
    }

    /**
     * The background indexer (same outbox pattern as anchoring, ADR-0015).
     *
     * @param lease how long one indexer owns a version; renewed after every slice, so it only has to cover one
     *              slice (two model requests of up to 60 s each, with retries) plus the writes
     * @param maxBackoff upper bound of the wait between attempts; model, Milvus and Elasticsearch outages all
     *                   retry until they recover
     */
    public record Dispatch(@DefaultValue("true") boolean enabled, @DefaultValue("2s") Duration pollInterval,
            @DefaultValue("5") int batchSize, @DefaultValue("5m") Duration lease,
            @DefaultValue("2s") Duration initialBackoff, @DefaultValue("5m") Duration maxBackoff) {
    }
}
