package com.retail.pricing.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.ZoneId;

@ConfigurationProperties(prefix = "pricing")
public record PricingProperties(String businessZone, boolean devAuth, String corsOrigins, Scheduler scheduler,
                                Kafka kafka, Simulation simulation, boolean demoSeed) {

    public record Scheduler(long activationIntervalMs, long outboxIntervalMs) {}

    public record Kafka(boolean enabled) {}

    public record Simulation(long cellDelayMs) {}

    public ZoneId zone() {
        return ZoneId.of(businessZone == null ? "Asia/Kolkata" : businessZone);
    }
}
