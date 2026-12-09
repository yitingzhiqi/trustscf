package io.github.yitingzhiqi.trustscf.iot.ingest;

import io.github.yitingzhiqi.trustscf.iot.api.DeviceSignatures;
import java.security.PublicKey;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Keys in one Redis hash per environment, {@code iot:<env>:device-keys}, written with HSETNX so
 * two concurrent registrations cannot overwrite each other. Decoded keys are cached in memory:
 * keys never change once registered, so the cache needs no invalidation.
 */
class RedisDeviceKeyRegistry implements DeviceKeyRegistry {

    private final StringRedisTemplate redis;
    private final String hashKey;
    private final ConcurrentMap<String, PublicKey> cache = new ConcurrentHashMap<>();

    RedisDeviceKeyRegistry(StringRedisTemplate redis, String env) {
        this.redis = redis;
        this.hashKey = "iot:" + env + ":device-keys";
    }

    @Override
    public Registration register(String deviceId, String publicKeyBase64) {
        if (Boolean.TRUE.equals(redis.opsForHash().putIfAbsent(hashKey, deviceId, publicKeyBase64))) {
            return Registration.CREATED;
        }
        return publicKeyBase64.equals(redis.opsForHash().get(hashKey, deviceId))
                ? Registration.UNCHANGED : Registration.CONFLICT;
    }

    @Override
    public PublicKey find(String deviceId) {
        var cached = cache.get(deviceId);
        if (cached != null) {
            return cached;
        }
        var stored = (String) redis.opsForHash().get(hashKey, deviceId);
        if (stored == null) {
            return null;
        }
        var key = DeviceSignatures.decodePublicKey(stored);
        cache.put(deviceId, key);
        return key;
    }
}
