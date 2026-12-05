package lucasslf.battle_service.infra;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import lucasslf.battle_service.event.BattleFailedEvent;
import lucasslf.battle_service.event.BattleFinishedEvent;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
@lucasslf.battle_service.RunnerRole
public class KafkaSender {

    private static final Logger log =
            LoggerFactory.getLogger(KafkaSender.class);

    private final KafkaTemplate<String, String> kafkaTemplate;

    public KafkaSender(KafkaTemplate<String, String> kafkaTemplate) {
        this.kafkaTemplate = kafkaTemplate;
    }

    // Package-visible so tests can stub signing (env keys are not
    // set under surefire); production always signs (issue #83).
    java.util.function.Consumer<ProducerRecord<String, String>> signer =
            EventSigning::sign;

    int maxAttempts = 3;
    long sendTimeoutSeconds = 15;
    long retryDelayMillis = 500;

    /**
     * Issue #150: this used to be fire-and-forget — the returned
     * future was ignored, so an async delivery failure silently
     * lost the battle result and the ladder waited forever. Now
     * each attempt blocks on the broker ack (producer config:
     * acks=all + idempotence, see application.yml), failures retry
     * the SAME signed payload (same event/battle ids, so the
     * results recorder dedupes a delivery that actually landed),
     * and exhausting the attempts throws instead of vanishing.
     */
    public void sendBattleFinishedEvent(BattleFinishedEvent event) {
        // Log line wording is grepped by scripts/smoke-test*.sh.
        sendEvent("Battle Finished", event.toJson());
    }

    /**
     * Infra-before-start failure signal driving bounded
     * private-ladder retries. Same acked/retrying delivery as
     * BattleFinished: losing it silently would leave the battle
     * pending until the stale-battle backstop notices.
     */
    public void sendBattleFailedEvent(BattleFailedEvent event) {
        sendEvent("Battle Failed", event.toJson());
    }

    private void sendEvent(String eventName, String json) {
        log.info("Sending " + eventName + " event: " + json);
        Exception lastFailure = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            // Fresh record per attempt; same payload bytes, so the
            // signature and event/battle ids are identical.
            ProducerRecord<String, String> record = new ProducerRecord<>(
                    "robot-championship.championships", json);
            // Sign the exact payload bytes (issue #83).
            signer.accept(record);
            try {
                SendResult<String, String> result = kafkaTemplate
                        .send(record)
                        .get(sendTimeoutSeconds, TimeUnit.SECONDS);
                if (result == null) {
                    throw new IllegalStateException(
                            "Kafka send returned no result");
                }
                return;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(
                        "Interrupted sending " + eventName + " event", e);
            } catch (ExecutionException | TimeoutException
                     | RuntimeException e) {
                lastFailure = e;
                log.error("ERROR: " + eventName + " delivery "
                        + "failed (attempt " + attempt + "/"
                        + maxAttempts + "): " + e);
                if (attempt < maxAttempts) {
                    sleepBeforeRetry(eventName, attempt);
                }
            }
        }
        throw new IllegalStateException(
                eventName + " delivery failed after " + maxAttempts
                        + " attempts", lastFailure);
    }

    private void sleepBeforeRetry(String eventName, int attempt) {
        try {
            Thread.sleep(retryDelayMillis * attempt);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(
                    "Interrupted retrying " + eventName + " send", e);
        }
    }
}
