package lucasslf.battle_service;

import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.scheduling.annotation.EnableScheduling;


@SpringBootApplication
@EnableScheduling
public class BattleServiceApplication {

    public static void main(String[] args) {
        BattleRole role = BattleRole.fromEnv();
        System.out.println("battle-service role: " + role);
        SpringApplicationBuilder builder =
                new SpringApplicationBuilder(BattleServiceApplication.class);
        if (role == BattleRole.RUNNER) {
            // Runners have no HTTP surface at all: no recording API,
            // no port to publish, nothing to probe. Kafka consumer
            // threads keep the JVM alive.
            builder.web(WebApplicationType.NONE);
        }
        builder.run(args);
    }

}
