package com.demo.upimesh.config;

import com.demo.upimesh.model.AccountView;
import com.demo.upimesh.service.AccountService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.cache.RedisCacheManagerBuilderCustomizer;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.serializer.Jackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext.SerializationPair;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.time.Duration;

@Configuration
@EnableScheduling
@EnableCaching
public class AppConfig {

    /**
     * When the cache is Redis (spring.cache.type=redis): store cached accounts
     * as readable JSON under "upi:cache:accounts::{vpa}", for at most 5 minutes.
     * The TTL is only a safety net; writes evict entries straight away.
     */
    @Bean
    RedisCacheManagerBuilderCustomizer accountCacheConfig(ObjectMapper objectMapper) {
        return builder -> builder.withCacheConfiguration(AccountService.CACHE,
                RedisCacheConfiguration.defaultCacheConfig()
                        .prefixCacheNameWith("upi:cache:")
                        .entryTtl(Duration.ofMinutes(5))
                        .disableCachingNullValues()
                        .serializeValuesWith(SerializationPair.fromSerializer(
                                new Jackson2JsonRedisSerializer<>(objectMapper, AccountView.class))));
    }
}
