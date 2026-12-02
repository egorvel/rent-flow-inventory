package com.rentflow;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.DockerClientFactory;

import com.github.dockerjava.api.DockerClient;
import com.rentflow.model.InventoryItem;
import com.rentflow.model.InventoryStatus;
import com.rentflow.repository.InventoryRepository;
import com.rentflow.repository.InventoryStatusHistoryRepository;
import com.rentflow.repository.ReservationCancellationInboxRepository;
import com.rentflow.service.InventoryService;
import com.rentflow.support.PostgresIntegrationTest;

import io.micrometer.core.instrument.MeterRegistry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "inventory.kafka.reservation-cancellation.retry.initial-backoff=100ms")
@ActiveProfiles({"test", "local", "kafka-secured"})
@EnabledIfEnvironmentVariable(
        named = "INVENTORY_KAFKA_FIXTURE_PROJECT",
        matches = "rentflow-kafka-fixture-[a-z0-9][a-z0-9-]*")
class InventorySecuredKafkaIT extends PostgresIntegrationTest {
    private static final String TOPIC = "rentflow.reservation.cancelled.v1";
    private static final String DLT = "rentflow.inventory.reservation-cancellation.dlt.v1";
    private static final String GROUP = "rentflow.inventory.reservation-cancellation.v1";

    @DynamicPropertySource
    static void fixtureBootstrap(DynamicPropertyRegistry registry) {
        registry.add(
                "spring.kafka.bootstrap-servers", () -> System.getenv("INVENTORY_KAFKA_FIXTURE_BOOTSTRAP_SERVERS"));
    }

    @Autowired
    private ApplicationContext context;

    @Autowired
    private KafkaListenerEndpointRegistry listeners;

    @Autowired
    private InventoryRepository inventory;

    @Autowired
    private InventoryStatusHistoryRepository history;

    @Autowired
    private ReservationCancellationInboxRepository inbox;

    @Autowired
    private MeterRegistry metrics;

    @MockitoSpyBean
    private InventoryService service;

    @Test
    void consumesAndRecoversUnderTheFixturePolicy() throws Exception {
        assertThat(context.getBeansOfType(NewTopic.class)).isEmpty();
        Map<String, Object> publisher = clientProperties("reservation-events");
        publisher.put("enable.idempotence", true);
        publisher.put("acks", "all");
        publisher.put("max.block.ms", 20000);
        try (KafkaProducer<byte[], byte[]> producer =
                        new KafkaProducer<>(publisher, new ByteArraySerializer(), new ByteArraySerializer());
                Admin monitor = Admin.create(clientProperties("kafka-monitor"))) {
            String serial = reserveItem();
            UUID eventId = UUID.randomUUID();
            byte[] event = cancellation(eventId, serial);
            doThrow(new IllegalStateException("Transient Inventory test failure"))
                    .doCallRealMethod()
                    .when(service)
                    .releaseAfterCancellation(
                            argThat(candidate -> candidate.eventId().equals(eventId)));
            double retries = records("retry");
            RecordMetadata original = send(producer, serial, event);
            await(() -> inbox.existsById(eventId) && records("retry") == retries + 1);
            assertThat(inventory.findById(serial).orElseThrow().getStatus()).isEqualTo(InventoryStatus.AVAILABLE);
            assertThat(history.count()).isOne();

            listeners.stop();
            double duplicates = records("duplicate");
            RecordMetadata duplicate = send(producer, serial, event);
            listeners.start();
            await(() -> records("duplicate") == duplicates + 1);
            assertThat(history.count()).isOne();
            assertCommitted(monitor, duplicate);
            assertThat(duplicate.partition()).isEqualTo(original.partition());

            assertDeliveredToDlt(producer, monitor);
            restartFixtureBroker();
            String afterRestart = reserveItem();
            UUID recoveredEvent = UUID.randomUUID();
            RecordMetadata recovered = send(producer, afterRestart, cancellation(recoveredEvent, afterRestart));
            await(() -> inbox.existsById(recoveredEvent));
            assertCommitted(monitor, recovered);
            assertDeliveredToDlt(producer, monitor);
        }
    }

    private void assertDeliveredToDlt(KafkaProducer<byte[], byte[]> producer, Admin monitor) throws Exception {
        String key = UUID.randomUUID().toString();
        double deadLetters = records("dead_letter");
        TopicPartition destination = new TopicPartition(DLT, 0);
        long before = latestOffset(monitor, destination);
        RecordMetadata malformed = producer.send(new ProducerRecord<>(
                        TOPIC, destination.partition(), key.getBytes(StandardCharsets.UTF_8), new byte[] {'{'}))
                .get(25, TimeUnit.SECONDS);
        await(() -> records("dead_letter") == deadLetters + 1);
        assertThat(latestOffset(monitor, destination)).isEqualTo(before + 1);
        assertCommitted(monitor, malformed);
    }

    private static long latestOffset(Admin monitor, TopicPartition partition) throws Exception {
        return monitor.listOffsets(Map.of(partition, OffsetSpec.latest()))
                .partitionResult(partition)
                .get(10, TimeUnit.SECONDS)
                .offset();
    }

    private static void assertCommitted(Admin monitor, RecordMetadata sent) throws Exception {
        TopicPartition source = new TopicPartition(TOPIC, sent.partition());
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (System.nanoTime() < deadline) {
            org.apache.kafka.clients.consumer.OffsetAndMetadata offset = monitor.listConsumerGroupOffsets(GROUP)
                    .partitionsToOffsetAndMetadata()
                    .get(5, TimeUnit.SECONDS)
                    .get(source);
            if (offset != null && offset.offset() > sent.offset()) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Inventory did not commit the cancellation offset");
    }

    private static void restartFixtureBroker() {
        String project = System.getenv("INVENTORY_KAFKA_FIXTURE_PROJECT");
        DockerClient docker = DockerClientFactory.instance().client();
        String id =
                docker.inspectContainerCmd(project + "-rentflow-kafka-1").exec().getId();
        try {
            docker.stopContainerCmd(id).withTimeout(10).exec();
            assertThat(docker.inspectContainerCmd(id).exec().getState().getRunning())
                    .isFalse();
        } finally {
            docker.startContainerCmd(id).exec();
        }
    }

    private static Map<String, Object> clientProperties(String identity) throws IOException {
        Path directory = Path.of(System.getenv("INVENTORY_KAFKA_CONFIG_DIR"))
                .resolve("../../client")
                .normalize();
        Properties file = new Properties();
        try (Reader reader = Files.newBufferedReader(directory.resolve(identity + ".properties"))) {
            file.load(reader);
        }
        Map<String, Object> settings = new HashMap<>();
        file.forEach((key, value) -> settings.put(key.toString(), value));
        settings.put("ssl.truststore.location", directory.resolve("ca.pem").toString());
        settings.put("bootstrap.servers", System.getenv("INVENTORY_KAFKA_FIXTURE_BOOTSTRAP_SERVERS"));
        return settings;
    }

    private String reserveItem() {
        String serial = "SECURED-" + UUID.randomUUID().toString().substring(0, 8);
        inventory.saveAndFlush(new InventoryItem(serial, "Drill", "Secured Kafka", InventoryStatus.RESERVED));
        return serial;
    }

    private static RecordMetadata send(KafkaProducer<byte[], byte[]> producer, String key, byte[] payload)
            throws Exception {
        return producer.send(new ProducerRecord<>(TOPIC, key.getBytes(StandardCharsets.UTF_8), payload))
                .get(25, TimeUnit.SECONDS);
    }

    private static byte[] cancellation(UUID eventId, String serial) {
        return """
                {"eventId":"%s","eventType":"ReservationCancelled","eventVersion":1,
                 "occurredAt":"%s","serialNumber":"%s"}
                """.formatted(eventId, Instant.now(), serial).getBytes(StandardCharsets.UTF_8);
    }

    private double records(String outcome) {
        return metrics.counter("inventory.reservation.cancellation.records", "outcome", outcome)
                .count();
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(100);
        }
        assertThat(condition.getAsBoolean())
                .as("Secured Kafka processing completed")
                .isTrue();
    }
}
