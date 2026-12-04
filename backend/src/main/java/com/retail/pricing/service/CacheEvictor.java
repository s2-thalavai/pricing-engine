package com.retail.pricing.service;

import com.retail.pricing.config.AppConfig;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Component;

/**
 * Event-driven cache eviction (ADR-005). In a multi-pod deployment each pod also consumes price-changed events and
 * calls the same methods; here the publisher calls them directly after activation.
 */
@Component
public class CacheEvictor {

    private final CacheManager caches;

    public CacheEvictor(CacheManager caches) {
        this.caches = caches;
    }

    public void sku(String sku, String uom) {
        Cache c = caches.getCache(AppConfig.CACHE_PRICES);
        if (c != null) c.evict(sku + "|" + uom);
    }

    public void account(String accountId) {
        Cache c = caches.getCache(AppConfig.CACHE_CONTRACTS);
        if (c != null) c.evict(accountId);
    }

    public void all() {
        caches.getCacheNames().forEach(n -> {
            Cache c = caches.getCache(n);
            if (c != null) c.clear();
        });
    }
}
