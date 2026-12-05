package lucasslf.battle_service.infra;

import lucasslf.battle_service.event.BattleFinishedEvent;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

@Component
@lucasslf.battle_service.RunnerRole
public class KafkaSender {

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    public void sendBattleFinishedEvent(BattleFinishedEvent event) {
        System.out.println("Sending Battle Finished event: "+event.toString());
        ProducerRecord<String, String> record = new ProducerRecord<>(
                "robot-championship.championships", event.toString());
        // Sign the exact payload bytes (issue #83).
        EventSigning.sign(record);
        kafkaTemplate.send(record);
    }
}
