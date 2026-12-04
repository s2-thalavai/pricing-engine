package com.retail.pricing.publisher;

import java.util.Map;

/** Destination for outbox events. {@link KafkaEventSink} in production, {@link LoggingEventSink} for local runs. */
public interface EventSink {

    /**
     * Publishes one CloudEvent (structured JSON mode). Must block until the broker acknowledges, so the relay only
     * marks the outbox row published after a durable write (at-least-once delivery, ADR-003).
     */
    void publish(String topic, String key, Map<String, Object> cloudEvent) throws Exception;
}
