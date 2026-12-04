package com.retail.pricing.publisher;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Map;

/** Local/dev sink: logs events so the outbox drains without a broker. Enabled when pricing.kafka.enabled=false. */
@Component
@ConditionalOnProperty(name = "pricing.kafka.enabled", havingValue = "false", matchIfMissing = true)
public class LoggingEventSink implements EventSink {

    private static final Logger log = LoggerFactory.getLogger("pricing.events");

    @Override
    public void publish(String topic, String key, Map<String, Object> cloudEvent) {
        log.info("[{}] key={} id={} subject={}", topic, key, cloudEvent.get("id"), cloudEvent.get("subject"));
    }
}
