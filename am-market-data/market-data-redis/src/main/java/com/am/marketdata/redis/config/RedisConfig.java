package com.am.marketdata.redis.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.am.marketdata.common.log.AppLogger;
import com.am.libraries.featureflag.service.GrowthBookService;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.serializer.Jackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import java.time.Duration;

/**
 * Redis configuration for market data caching
 */
@Configuration
@EnableCaching
@Profile("!isolated")
public class RedisConfig {

    private final AppLogger log = AppLogger.getLogger();

    @Value("${spring.data.redis.host}")
    private String redisHost;

    @Value("${spring.data.redis.username:}")
    private String redisUsername;

    @Value("${spring.data.redis.password}")
    private String redisPassword;

    @Value("${spring.data.redis.port:6379}")
    private int redisPort;

    @Value("${market.data.cache.ttl.seconds:300}")
    private long cacheTimeToLiveSeconds;

    @Value("${market.redis.command-timeout-ms:2000}")
    private long redisCommandTimeoutMs;

    @Value("${market.redis.connect-timeout-ms:2000}")
    private long redisConnectTimeoutMs;

    @Value("${market.redis.failure-cooldown-ms:30000}")
    private long redisFailureCooldownMs;

    /**
     * Redis connection factory
     */
    @Bean
    public RedisConnectionFactory redisConnectionFactory() {
        RedisStandaloneConfiguration redisConfig = new RedisStandaloneConfiguration();

        log.info("redisConnectionFactory", "Redis connection details - Host: " + redisHost + ", Port: " + redisPort);
        log.info("redisConnectionFactory", "Redis password is "
                + (redisPassword != null && !redisPassword.isEmpty() ? "provided" : "not provided"));

        redisConfig.setHostName(redisHost);
        redisConfig.setPort(redisPort);

        if (redisUsername != null && !redisUsername.isBlank()) {
            log.info("redisConnectionFactory", "Setting Redis username for authentication");
            redisConfig.setUsername(redisUsername.trim());
        }

        if (redisPassword != null && !redisPassword.isEmpty()) {
            log.info("redisConnectionFactory", "Setting Redis password for authentication");
            redisConfig.setPassword(redisPassword);
        } else {
            log.warn("redisConnectionFactory", "No Redis password provided, connecting without authentication");
        }

        SocketOptions socketOptions = SocketOptions.builder()
                .connectTimeout(Duration.ofMillis(redisConnectTimeoutMs))
                .build();
        ClientOptions clientOptions = ClientOptions.builder()
                .socketOptions(socketOptions)
                .build();
        org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration clientConfiguration =
                org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration.builder()
                        .commandTimeout(Duration.ofMillis(redisCommandTimeoutMs))
                        .clientOptions(clientOptions)
                        .build();

        return new LettuceConnectionFactory(redisConfig, clientConfiguration);
    }

    @Bean
    public RedisAvailabilityGuard redisAvailabilityGuard() {
        return new RedisAvailabilityGuard(redisFailureCooldownMs);
    }

    /**
     * ObjectMapper configured with JavaTimeModule for handling Java 8 date/time
     * types
     * Using @Qualifier to avoid conflicts with other ObjectMapper beans
     * Using @Primary to make this the default ObjectMapper when no qualifier is
     * specified
     */
    @Bean
    @Primary
    @Qualifier("redisObjectMapper")
    public ObjectMapper redisObjectMapper() {
        ObjectMapper objectMapper = new ObjectMapper();
        objectMapper.registerModule(new JavaTimeModule());
        objectMapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        return objectMapper;
    }

    /**
     * Redis template for operations with JSR310 support
     */
    @Bean
    public RedisTemplate<String, Object> redisTemplate(
            @Qualifier("redisObjectMapper") ObjectMapper redisObjectMapper,
            java.util.Optional<GrowthBookService> growthBookServiceOpt,
            RedisAvailabilityGuard redisAvailabilityGuard) {
        RedisTemplate<String, Object> template = new FeatureFlaggedRedisTemplate<>(
                growthBookServiceOpt.orElse(null), redisAvailabilityGuard);
        template.setConnectionFactory(redisConnectionFactory());
        template.setKeySerializer(new StringRedisSerializer());

        // Create Jackson serializer with JSR310 support (non-deprecated approach)
        Jackson2JsonRedisSerializer<Object> serializer = new Jackson2JsonRedisSerializer<>(redisObjectMapper,
                Object.class);

        template.setValueSerializer(serializer);
        template.setHashKeySerializer(new StringRedisSerializer());
        template.setHashValueSerializer(serializer);
        template.afterPropertiesSet();
        return template;
    }

    @Bean
    @Primary
    public StringRedisTemplate stringRedisTemplate(
            java.util.Optional<GrowthBookService> growthBookServiceOpt,
            RedisAvailabilityGuard redisAvailabilityGuard) {
        FeatureFlaggedStringRedisTemplate template = new FeatureFlaggedStringRedisTemplate(
                growthBookServiceOpt.orElse(null), redisAvailabilityGuard);
        template.setConnectionFactory(redisConnectionFactory());
        template.setKeySerializer(new StringRedisSerializer());
        template.setValueSerializer(new StringRedisSerializer());
        template.setHashKeySerializer(new StringRedisSerializer());
        template.setHashValueSerializer(new StringRedisSerializer());
        template.afterPropertiesSet();
        return template;
    }

    /**
     * Redis cache manager with TTL configuration and JSR310 support
     */
    @Bean
    public RedisCacheManager cacheManager(RedisConnectionFactory connectionFactory,
            @Qualifier("redisObjectMapper") ObjectMapper redisObjectMapper) {
        // Create Jackson serializer with JSR310 support (non-deprecated approach)
        Jackson2JsonRedisSerializer<Object> serializer = new Jackson2JsonRedisSerializer<>(redisObjectMapper,
                Object.class);

        RedisCacheConfiguration config = RedisCacheConfiguration.defaultCacheConfig()
                .entryTtl(Duration.ofSeconds(cacheTimeToLiveSeconds))
                .serializeKeysWith(
                        RedisSerializationContext.SerializationPair.fromSerializer(new StringRedisSerializer()))
                .serializeValuesWith(RedisSerializationContext.SerializationPair.fromSerializer(serializer))
                .disableCachingNullValues();

        return RedisCacheManager.builder(connectionFactory)
                .cacheDefaults(config)
                .build();
    }
}


// test
