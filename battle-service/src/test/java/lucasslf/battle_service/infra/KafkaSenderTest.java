package lucasslf.battle_service.infra;

import lucasslf.battle_service.core.BattleResult;
import lucasslf.battle_service.event.BattleFinishedEvent;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Issue #150: BattleFinished delivery is awaited, retried with the
 * identical payload, and throws after exhausting attempts instead
 * of failing silently.
 */
@ExtendWith(MockitoExtension.class)
class KafkaSenderTest {

    @Mock
    KafkaTemplate<String, String> kafkaTemplate;

    private KafkaSender sender() {
        KafkaSender sender = new KafkaSender();
        sender.kafkaTemplate = kafkaTemplate;
        sender.signer = record -> { };
        sender.retryDelayMillis = 0;
        return sender;
    }

    private BattleFinishedEvent event() {
        String battleId = UUID.randomUUID().toString();
        return new BattleFinishedEvent(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                new BattleResult(battleId, "A", 100, 0, 0, 0, 0, 0, 1, 0),
                new BattleResult(battleId, "B", 50, 0, 0, 0, 0, 0, 0, 1));
    }

    private CompletableFuture<SendResult<String, String>> delivered(
            ProducerRecord<String, String> record) {
        RecordMetadata metadata = new RecordMetadata(
                new TopicPartition(record.topic(), 0), 0, 0,
                System.currentTimeMillis(), 0, 0);
        return CompletableFuture.completedFuture(
                new SendResult<>(record, metadata));
    }

    @Test
    void successfulDeliveryReturnsAfterAck() {
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenAnswer(invocation -> delivered(invocation.getArgument(0)));

        sender().sendBattleFinishedEvent(event());

        verify(kafkaTemplate, times(1)).send(any(ProducerRecord.class));
    }

    @Test
    void failedDeliveryRetriesIdenticalPayload() {
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.failedFuture(
                        new RuntimeException("broker down")))
                .thenAnswer(invocation -> delivered(invocation.getArgument(0)));

        sender().sendBattleFinishedEvent(event());

        ArgumentCaptor<ProducerRecord<String, String>> captor =
                ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafkaTemplate, times(2)).send(captor.capture());
        List<ProducerRecord<String, String>> records = captor.getAllValues();
        // Same payload bytes => same event/battle ids, so a delivery
        // that actually landed dedupes downstream.
        assertEquals(records.get(0).value(), records.get(1).value());
        assertEquals("robot-championship.championships",
                records.get(0).topic());
    }

    @Test
    void exhaustingAttemptsThrowsInsteadOfVanishing() {
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.failedFuture(
                        new RuntimeException("broker down")));

        KafkaSender sender = sender();
        IllegalStateException thrown = assertThrows(
                IllegalStateException.class,
                () -> sender.sendBattleFinishedEvent(event()));
        assertTrue(thrown.getMessage().contains("3 attempts"));
        verify(kafkaTemplate, times(3)).send(any(ProducerRecord.class));
    }
}
