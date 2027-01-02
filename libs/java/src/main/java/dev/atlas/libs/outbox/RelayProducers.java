package dev.atlas.libs.outbox;

import static java.util.Map.entry;

import java.util.Map;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;

/** The relay's Kafka producer. */
public final class RelayProducers {

    private RelayProducers() {}

    /**
     * Idempotent, and an acknowledgement means all in-sync copies. Its waits are short, because the relay itself retries
     * for ever, and a stop must not wait for a broker that is gone.
     */
    public static Producer<String, byte[]> create(String bootstrapServers, String clientId) {
        return new KafkaProducer<>(settings(bootstrapServers, clientId));
    }

    static Map<String, Object> settings(String bootstrapServers, String clientId) {
        return Map.ofEntries(
                entry(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers),
                entry(ProducerConfig.CLIENT_ID_CONFIG, clientId),
                // An acknowledged event survives the loss of a broker.
                entry(ProducerConfig.ACKS_CONFIG, "all"),
                // The producer's own retries neither repeat a record nor reorder a partition.
                entry(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true),
                // The most with which idempotence still keeps the order.
                entry(ProducerConfig.MAX_IN_FLIGHT_REQUESTS_PER_CONNECTION, 5),
                // No count ends the retries before the delivery timeout does.
                entry(ProducerConfig.RETRIES_CONFIG, Integer.MAX_VALUE),
                // Records of one pass share requests, and a wait this short does not reorder them.
                entry(ProducerConfig.LINGER_MS_CONFIG, 5),
                // The broker's usual limit. A larger record is refused at once, before anything behind it is sent, and
                // no request grows beyond this in memory.
                entry(ProducerConfig.MAX_REQUEST_SIZE_CONFIG, 1_048_576),
                entry(ProducerConfig.MAX_BLOCK_MS_CONFIG, 5_000),
                entry(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 10_000),
                entry(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 30_000),
                entry(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class),
                entry(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class));
    }
}
