package io.github.yitingzhiqi.trustscf.reconcile.intake;

import io.github.yitingzhiqi.trustscf.reconcile.ReconcileProperties;
import io.github.yitingzhiqi.trustscf.reconcile.document.DocumentService;
import io.github.yitingzhiqi.trustscf.scf.events.OrderEvent;
import io.github.yitingzhiqi.trustscf.scf.events.OrderEventDocuments;
import io.github.yitingzhiqi.trustscf.scf.events.ScfTopics;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Turns scf-core order events into ORDER and RECEIPT documents (T111, ADR-0013 addendum). scf-core is the
 * source party of both and anchored them when it committed the event; the mapping is the shared
 * {@link OrderEventDocuments}, so the stored document hashes to exactly what is on chain.
 *
 * <p>Idempotent without a table of seen event ids: {@link DocumentService} stores by content, so a redelivered
 * event, or the same event published twice after an scf-core crash, finds its document already stored.
 * Offsets are committed after the listener returns; a crash in between only means another redelivery.
 */
@Component
class ScfOrderEventListener {

    private static final Logger log = LoggerFactory.getLogger(ScfOrderEventListener.class);

    private final DocumentService documents;
    private final JsonMapper json;
    private final String topic;

    ScfOrderEventListener(DocumentService documents, JsonMapper json, ReconcileProperties properties) {
        this.documents = documents;
        this.json = json;
        this.topic = ScfTopics.forEnv(properties.scfEvents().env(), ScfTopics.ORDER_EVENTS);
    }

    /** Read by the listener annotation ({@code __listener}). */
    public String getTopic() {
        return topic;
    }

    // idIsGroup = false: otherwise the listener id would replace spring.kafka.consumer.group-id (<env>.reconcile).
    @KafkaListener(id = "reconcile-scf-order-events", idIsGroup = false, topics = "#{__listener.topic}",
            autoStartup = "${trustscf.reconcile.scf-events.enabled:true}")
    void onOrderEvent(ConsumerRecord<String, String> record) {
        // Malformed JSON or an invalid event throws here and is skipped by the error handler (not retryable).
        OrderEvent event = json.readValue(record.value(), OrderEvent.class);
        if (event.schemaVersion() != OrderEvent.SCHEMA_VERSION) {
            log.warn("Skipping order event {} with unknown schema version {}", event.eventId(), event.schemaVersion());
            return;
        }
        OrderEventDocuments.toDocument(event).ifPresentOrElse(d -> {
            DocumentService.Submitted s = documents.submit(d);
            log.info("Order event {} ({} {}) -> {} {}", event.eventId(), event.type(), event.orderNo(),
                    d.businessKey(), s.created() ? "stored" : "already stored");
        }, () -> log.debug("Order event {} ({}) carries no reconciliation document", event.eventId(), event.type()));
    }
}
