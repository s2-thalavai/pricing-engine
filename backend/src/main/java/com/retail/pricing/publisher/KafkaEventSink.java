package com.retail.pricing.publisher;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Kafka sink. Topics follow the AsyncAPI contract (pricing.price-changed.v1 …); key = sku:zone so all changes for
 * one item/zone stay ordered on one partition. Payload is JSON CloudEvents (structured mode); the AsyncAPI spec's
 * Avro encoding can be swapped in with a schema-registry serializer. Uses Boot's auto-configured template
 * (String key/value serializers, acks=all, idempotent producer — see application.yml).
 */
@Component
@ConditionalOnProperty(name = "pricing.kafka.enabled", havingValue = "true")
public class KafkaEventSink implements EventSink {

    private final KafkaTemplate<String, String> template;
    private final ObjectMapper mapper;

    public KafkaEventSink(KafkaTemplate<String, String> template, ObjectMapper mapper) {
        this.template = template;
        this.mapper = mapper;
    }

    @Override
    public void publish(String topic, String key, Map<String, Object> cloudEvent) throws Exception {
        template.send(topic, key, mapper.writeValueAsString(cloudEvent)).get(10, TimeUnit.SECONDS);
    }
}
