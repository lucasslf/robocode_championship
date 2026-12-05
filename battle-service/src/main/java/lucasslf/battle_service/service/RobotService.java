package lucasslf.battle_service.service;

import lucasslf.battle_service.domain.Robot;
import lucasslf.battle_service.domain.RobotRepository;
import lucasslf.battle_service.event.RobotCreatedEvent;
import lucasslf.battle_service.infra.RobotDownloader;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.UncheckedIOException;
import java.net.MalformedURLException;
import java.net.URL;

@Component
@lucasslf.battle_service.RunnerRole
public class RobotService {

    @Autowired
    RobotRepository repository;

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
            System.err.println("Failed to download robot " + robot.getFileName()
                    + ": " + ex.getMessage());
            ex.printStackTrace();
        }
    }
}
