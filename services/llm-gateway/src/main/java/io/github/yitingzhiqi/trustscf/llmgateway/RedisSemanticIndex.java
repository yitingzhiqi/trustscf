package io.github.yitingzhiqi.trustscf.llmgateway;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.data.redis.serializer.RedisSerializer;

/**
 * One Redis vector set (core since Redis 8) per context: elements are answer keys, attributes hold the question.
 * Elements cannot expire on their own, so an element may outlive its answer; the reader removes it then.
 */
final class RedisSemanticIndex implements SemanticIndex {

    // TRUTH scans all elements: exact, and cheap for the few hundred a scope may hold.
    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> NEAREST = RedisScript.of("""
            local found = redis.call('VSIM', KEYS[1], 'FP32', ARGV[1], 'WITHSCORES', 'COUNT', ARGV[2], 'TRUTH')
            local reply = {}
            for i = 1, #found, 2 do
                reply[#reply + 1] = found[i]
                reply[#reply + 1] = tostring(found[i + 1])
                reply[#reply + 1] = redis.call('VGETATTR', KEYS[1], found[i]) or ''
            end
            return reply
            """, List.class);

    // Attributes may be any string as long as no FILTER is used, so the question is stored as it is.
    private static final RedisScript<Long> ADD = RedisScript.of("""
            redis.call('VADD', KEYS[1], 'FP32', ARGV[1], ARGV[2], 'SETATTR', ARGV[3])
            while redis.call('VCARD', KEYS[1]) > tonumber(ARGV[4]) do
                local other = redis.call('VRANDMEMBER', KEYS[1])
                if other ~= ARGV[2] then
                    redis.call('VREM', KEYS[1], other)
                end
            end
            return redis.call('PEXPIRE', KEYS[1], ARGV[5])
            """, Long.class);

    private static final RedisScript<Long> REMOVE = RedisScript.of(
            "return redis.call('VREM', KEYS[1], ARGV[1])", Long.class);

    private final StringRedisTemplate redis;

    RedisSemanticIndex(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public boolean exists(String scope) {
        return Boolean.TRUE.equals(redis.hasKey(scope));
    }

    @Override
    public List<Candidate> nearest(String scope, float[] vector, int count) {
        List<?> reply = run(NEAREST, scope, floats(vector),
                utf8(Integer.toString(count)));
        var candidates = new ArrayList<Candidate>();
        for (int i = 0; reply != null && i + 2 < reply.size(); i += 3) {
            // Redis maps cosine −1..1 to 0..1.
            double similarity = 2 * Double.parseDouble((String) reply.get(i + 1)) - 1;
            candidates.add(new Candidate((String) reply.get(i), (String) reply.get(i + 2), similarity));
        }
        return candidates;
    }

    @Override
    public void add(String scope, float[] vector, String answerKey, String question, int maxEntries, Duration ttl) {
        run(ADD, scope, floats(vector), utf8(answerKey), utf8(question),
                utf8(Integer.toString(maxEntries)), utf8(Long.toString(Math.max(1, ttl.toMillis()))));
    }

    @Override
    public void remove(String scope, String answerKey) {
        redis.execute(REMOVE, List.of(scope), answerKey);
    }

    /** Sends arguments as they are: a vector is not text. Strings in the reply are decoded, numbers are not touched. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private <T> T run(RedisScript<T> script, String scope, byte[]... arguments) {
        return (T) redis.execute(script, RedisSerializer.byteArray(), (RedisSerializer) RedisSerializer.string(),
                List.of(scope), (Object[]) arguments);
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] floats(float[] vector) {
        var bytes = ByteBuffer.allocate(vector.length * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        for (float value : vector) {
            bytes.putFloat(value);
        }
        return bytes.array();
    }
}
