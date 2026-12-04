package com.retail.pricing.config;

import com.github.benmanes.caffeine.cache.Caffeine;
import com.retail.pricing.domain.guardrail.GuardrailEngine;
import com.retail.pricing.domain.resolution.PriceBook;
import com.retail.pricing.domain.resolution.PriceResolver;
import org.springframework.cache.CacheManager;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.time.Clock;
import java.time.Duration;

@Configuration
public class AppConfig {

    public static final String CACHE_PRICES = "prices";
    public static final String CACHE_ITEMS = "items";
    public static final String CACHE_ZONES = "zones";
    public static final String CACHE_STORE_ZONE = "storeZone";
    public static final String CACHE_CONTRACTS = "contracts";
    public static final String CACHE_ACCOUNTS = "accounts";

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    public PriceResolver priceResolver(PriceBook book) {
        return new PriceResolver(book);
    }

    @Bean
    public GuardrailEngine guardrailEngine() {
        return new GuardrailEngine();
    }

    /** L1 cache (ADR-005): 30 s TTL, 200k entries, plus explicit eviction on activation / contract change. */
    @Bean
    public CacheManager cacheManager() {
        CaffeineCacheManager m = new CaffeineCacheManager(CACHE_PRICES, CACHE_ITEMS, CACHE_ZONES, CACHE_STORE_ZONE, CACHE_CONTRACTS, CACHE_ACCOUNTS);
        m.setCaffeine(Caffeine.newBuilder().expireAfterWrite(Duration.ofSeconds(30)).maximumSize(200_000).recordStats());
        return m;
    }

    /** Workers for simulations and bulk uploads, isolated from request threads (simulation cannot starve checkout). */
    @Bean(name = "jobExecutor")
    public ThreadPoolTaskExecutor jobExecutor() {
        ThreadPoolTaskExecutor ex = new ThreadPoolTaskExecutor();
        ex.setCorePoolSize(2);
        ex.setMaxPoolSize(4);
        ex.setQueueCapacity(100);
        ex.setThreadNamePrefix("pricing-job-");
        ex.initialize();
        return ex;
    }

    @Bean
    public WebMvcConfigurer corsConfigurer(PricingProperties props) {
        return new WebMvcConfigurer() {
            @Override
            public void addCorsMappings(CorsRegistry registry) {
                registry.addMapping("/v1/**")
                        .allowedOrigins(props.corsOrigins().split(","))
                        .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                        .allowedHeaders("*")
                        .exposedHeaders("ETag", "Location", "X-Trace-Id", "Retry-After");
            }
        };
    }
}
