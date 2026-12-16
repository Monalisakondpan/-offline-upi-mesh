package com.demo.upimesh.service;

import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Pattern operations over Redis keys using SCAN, never KEYS: KEYS blocks the
 * whole Redis server while it walks every key.
 */
public final class RedisKeys {

    private RedisKeys() {}

    public static long count(StringRedisTemplate redis, String pattern) {
        return scan(redis, pattern).size();
    }

    public static void deleteAll(StringRedisTemplate redis, String pattern) {
        List<String> keys = scan(redis, pattern);
        if (!keys.isEmpty()) {
            redis.delete(keys);
        }
    }

    private static List<String> scan(StringRedisTemplate redis, String pattern) {
        ScanOptions options = ScanOptions.scanOptions().match(pattern).count(500).build();
        List<String> keys = redis.execute((RedisCallback<List<String>>) connection -> {
            List<String> found = new ArrayList<>();
            try (Cursor<byte[]> cursor = connection.keyCommands().scan(options)) {
                cursor.forEachRemaining(k -> found.add(new String(k, StandardCharsets.UTF_8)));
            }
            return found;
        });
        return keys == null ? List.of() : keys;
    }
}
