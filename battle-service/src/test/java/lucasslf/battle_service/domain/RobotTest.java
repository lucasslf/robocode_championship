package lucasslf.battle_service.domain;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class RobotTest {

    private static Robot robot(String url) {
        return new Robot(UUID.randomUUID(), "SmokeBotA", url);
    }

    @Test
    void fileNameIsTheLastUrlSegment() {
        Robot robot = robot("http://localhost:8080/_uploads/robots/smoke.SmokeBotA_1.0.jar");

        assertEquals("smoke.SmokeBotA_1.0.jar", robot.getFileName());
    }

    @Test
    void robocodeNameIsTheFileNameBeforeTheFirstUnderscore() {
        Robot robot = robot("http://localhost:8080/_uploads/robots/smoke.SmokeBotA_1.0.jar");

        assertEquals("smoke.SmokeBotA", robot.getRobocodeName());
    }

    @Test
    void robocodeNameWithoutUnderscoreThrows() {
        // A jar file without '_' in its name has no Robocode name to derive;
        // today this fails with StringIndexOutOfBoundsException instead of
        // a clear error. This test pins the current behaviour.
        Robot robot = robot("http://localhost:8080/_uploads/robots/SmokeBotA.jar");

        assertThrows(StringIndexOutOfBoundsException.class, robot::getRobocodeName);
    }
}
