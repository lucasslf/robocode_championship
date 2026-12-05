package lucasslf.battle_service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BattleRoleTest {

    @Test
    void unsetDefaultsToAllInOne() {
        assertEquals(BattleRole.ALL, BattleRole.from(null));
        assertEquals(BattleRole.ALL, BattleRole.from(""));
    }

    @Test
    void runnerAndApiParse() {
        assertEquals(BattleRole.RUNNER, BattleRole.from(" Runner "));
        assertEquals(BattleRole.API, BattleRole.from("api"));
        assertEquals(BattleRole.ALL, BattleRole.from("all"));
    }

    @Test
    void unknownRoleFailsFast() {
        assertThrows(IllegalArgumentException.class,
                () -> BattleRole.from("worker"));
    }
}
