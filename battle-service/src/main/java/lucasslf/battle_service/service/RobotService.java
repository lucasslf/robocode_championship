package lucasslf.battle_service.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import lucasslf.battle_service.domain.Robot;
import lucasslf.battle_service.domain.RobotRepository;
import lucasslf.battle_service.event.RobotCreatedEvent;
import lucasslf.battle_service.infra.RobotDownloader;
import org.springframework.stereotype.Component;

import java.io.UncheckedIOException;
import java.net.MalformedURLException;
import java.net.URL;

@Component
@lucasslf.battle_service.RunnerRole
public class RobotService {

    private static final Logger log =
            LoggerFactory.getLogger(RobotService.class);

    private final RobotRepository repository;

    public RobotService(RobotRepository repository) {
        this.repository = repository;
    }

    public void handle(RobotCreatedEvent event){
        Robot robot = new Robot(event.getRobotId(), event.getRobotName(), event.getRobotURL(),
                event.getJarSha256());
        repository.insert(robot);
        try {
            RobotDownloader.downloadRobot(robot);
        } catch (UncheckedIOException ex) {
            // The robot is already recorded; a jar that cannot be fetched
            // must not fail the handler, but the failure is logged with
            // its cause instead of being swallowed.
            log.error("Failed to download robot " + robot.getFileName(), ex);
        }
    }
}
