package lucasslf.battle_service.core;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lucasslf.battle_service.domain.Battle;
import lucasslf.battle_service.domain.Robot;
import lucasslf.battle_service.domain.RobotRepository;

import lucasslf.battle_service.event.BattleFinishedEvent;
import lucasslf.battle_service.infra.KafkaSender;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@Component
public class BattleManager {

    @Autowired
    RobotRepository robotRepository;

    @Autowired
    KafkaSender messageSender;


    public void runBattle(Battle battle){
        System.out.println("Preparing battle "+battle);
        List<UUID> robot_ids = new ArrayList<UUID>(){{
            add(battle.getRobot1()); add(battle.getRobot2());}};

        Iterable<Robot> robots = robotRepository.findAllById(robot_ids);
        Map<UUID, Robot> robotMap = new HashMap<UUID, Robot>();
        robots.forEach(robot -> robotMap.put(robot.getId(),robot));

        Robot robot1 = robotMap.get(battle.getRobot1());
        Robot robot2 = robotMap.get(battle.getRobot2());
        if (robot1 == null || robot2 == null) {
            // A robot missing from the repository (e.g. its RobotCreated
            // event was never seen) used to throw a NullPointerException
            // here, which the Kafka consumer retried forever (CI run #38).
            // Fail the battle cleanly instead: log it, run nothing, send
            // no BattleFinished event.
            UUID missingId = robot1 == null ? battle.getRobot1() : battle.getRobot2();
            System.out.println("BATTLE " + battle + " FAILED! Robot " + missingId
                    + " not found in repository; skipping battle.");
            return;
        }

        try {
            Runtime rt = Runtime.getRuntime();
            String[] commands = {
                    // Robocode 1.9.3.9 needs two flags to run on Java 21:
                    // -Djava.security.manager=allow so it may install its
                    // security manager (setting one throws by default since
                    // Java 17), and --add-opens for the jar-protocol package
                    // its URLJarCollector reflectively accesses.
                    "java", "-Djava.security.manager=allow",
                    "--add-opens", "java.base/sun.net.www.protocol.jar=ALL-UNNAMED",
                    "-cp", "robocode_libs/*", "StandAloneRobocodeBattleRunner", battle.getId().toString(), robot1.getRobocodeName(), robot2.getRobocodeName()
            };
            System.out.println("Command: "+ Arrays.stream(commands).reduce("", (command, element) -> command+" "+element));
            System.out.println("Starting");
            Process battleProcess = rt.exec(commands);
            Thread newThread = new Thread(() -> {
                BufferedReader stdInput = new BufferedReader(new
                        InputStreamReader(battleProcess.getInputStream()));

                BufferedReader stdError = new BufferedReader(new
                        InputStreamReader(battleProcess.getErrorStream()));

                // Read the output from the command
                System.out.println("Robocode battle output:\n");
                String s = null;
                Map<String, BattleResult> battleResults = new HashMap<String, BattleResult>();
                try{
                    while ((s = stdInput.readLine()) != null) {
                        if(s.contains("BattleResult")){
                            System.out.println("RESULT");
                            ObjectMapper mapper = new ObjectMapper();
                            Map<String, BattleResult> mapResult = mapper.readValue(s, new TypeReference<Map<String, BattleResult>>() {});
                            battleResults.put(mapResult.get("BattleResult").getRobotName(), mapResult.get("BattleResult"));
                        }
                    }
                    String robot1Name = robot1.getRobocodeName();
                    String robot2Name = robot2.getRobocodeName();

                    if(battleResults.size() == 2) {

                        BattleFinishedEvent event = new BattleFinishedEvent(battle.getChampionshipId(), battle.getRobot1(), battle.getRobot2(), battleResults.get(robot1Name), battleResults.get(robot2Name) );
                        messageSender.sendBattleFinishedEvent(event);
                    }else{
                        System.out.println("BATTLE "+battle+" "+robot1Name+" vs "+robot2Name+ " FAILED!");
                    }
                    // Read any errors from the attempted command
                    System.out.println("Errors:\n");
                    while ((s = stdError.readLine()) != null) {
                        System.out.println(s);
                    }
                }catch (IOException ex){
                    ex.printStackTrace();
                }
            });
            newThread.start();
        }catch (IOException ex){
            ex.printStackTrace();
        }

    }


}


