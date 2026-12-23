package io.github.yitingzhiqi.trustscf.llmgateway;

import java.time.LocalDate;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
interface UsageMapper extends UsageStore {

    @Override
    @Insert("""
            INSERT INTO llm_usage_record (
              request_id, created_at, usage_date, caller_id, endpoint, requested_provider, requested_model,
              served_provider, served_model, status, cache, attempts, prompt_tokens, completion_tokens, total_tokens,
              usage_missing, currency, input_price, output_price, cost, saved_cost, price_missing, latency_ms
            ) VALUES (
              #{requestId}, #{createdAt}, #{usageDate}, #{callerId}, #{endpoint}, #{requested.provider}, #{requested.model},
              #{servedProvider}, #{servedModel}, #{status}, #{cache}, #{attempts},
              #{tokens.prompt}, #{tokens.completion}, #{tokens.total}, #{usageMissing}, #{currency},
              #{inputPrice}, #{outputPrice}, #{cost}, #{savedCost}, #{priceMissing}, #{latencyMs}
            ) ON DUPLICATE KEY UPDATE request_id = request_id
            """)
    void insert(UsageRecord row);

    @Override
    @Select("""
            <script>
            SELECT usage_date, caller_id, served_provider, served_model, currency,
                   COUNT(*), SUM(cache IN ('hit', 'semantic_hit')), SUM(status NOT BETWEEN 200 AND 299),
                   COALESCE(SUM(prompt_tokens), 0), COALESCE(SUM(completion_tokens), 0), COALESCE(SUM(total_tokens), 0),
                   SUM(cost), SUM(saved_cost), SUM(price_missing), SUM(usage_missing)
            FROM llm_usage_record
            WHERE usage_date BETWEEN #{from} AND #{to}
            <if test="callerId != null">AND caller_id = #{callerId}</if>
            GROUP BY usage_date, caller_id, served_provider, served_model, currency
            ORDER BY usage_date, caller_id, served_provider, served_model, currency
            </script>
            """)
    List<Summary> summarize(@Param("from") LocalDate from, @Param("to") LocalDate to,
            @Param("callerId") String callerId);

    @Override
    @Select("""
            SELECT caller_id, endpoint, requested_provider, requested_model, COUNT(*),
                   SUM(cache IN ('hit', 'semantic_hit')), SUM(cache = 'semantic_hit'), SUM(cache IN ('miss', 'too_large')), SUM(cache = 'skip'),
                   SUM(cache = 'bypass'), SUM(cache = 'unavailable'), SUM(cache = 'disabled'),
                   COALESCE(SUM(CASE WHEN cache IN ('hit', 'semantic_hit') THEN total_tokens END), 0)
            FROM llm_usage_record
            WHERE usage_date BETWEEN #{from} AND #{to} AND cache <> 'semantic_check'
            GROUP BY caller_id, endpoint, requested_provider, requested_model
            ORDER BY caller_id, endpoint, requested_provider, requested_model
            """)
    List<OperationsController.CacheItem> summarizeCache(@Param("from") LocalDate from, @Param("to") LocalDate to);
}
