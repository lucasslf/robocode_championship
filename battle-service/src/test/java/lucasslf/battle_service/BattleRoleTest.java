package lucasslf.battle_service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BattleRoleTest {

    @Test
    void unsetDefaultsToAllInOne() {
        assertEquals(BattleRole.ALL, BattleRole.from(null));
        assertEquals(BattleRole.ALL, BattleRole.from(""));
        assertTrue(BattleRole.ALL.runsBattles());
        assertTrue(BattleRole.ALL.servesApi());
    }

    @Test
    void runnerAndApiAreDisjoint() {
        assertTrue(BattleRole.from("runner").runsBattles());
        assertFalse(BattleRole.from("runner").servesApi());
        assertFalse(BattleRole.from("api").runsBattles());
        assertTrue(BattleRole.from("api").servesApi());
        assertEquals(BattleRole.RUNNER, BattleRole.from(" Runner "));
    }

    @Test
    void unknownRoleFailsFast() {
        assertThrows(IllegalArgumentException.class,
                () -> BattleRole.from("worker"));
    }
}
