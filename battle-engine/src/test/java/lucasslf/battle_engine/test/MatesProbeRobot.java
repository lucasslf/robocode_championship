package lucasslf.battle_engine.test;

import robocode.TeamRobot;

/**
 * Pins the lone-robot team queries (real-bot-compat fix): the old
 * engine returns null from getTeammates() for a robot with no team
 * (not an empty array), and isTeammate() is true for the robot's own
 * name. SandboxDT null-checks getTeammates() to detect "no team"
 * and indexes [0] on a non-null array — our old empty array made it
 * throw ArrayIndexOutOfBounds in round 1 on every battle.
 */
public class MatesProbeRobot extends TeamRobot {

    private Boolean teammatesNull;
    private Boolean selfIsTeammate;
    private Boolean enemyIsTeammate;

    @Override
    public void run() {
        teammatesNull = getTeammates() == null;
        selfIsTeammate = isTeammate(getName());
        enemyIsTeammate = isTeammate("SomeOtherRobot");
        while (true) {
            execute();
        }
    }

    /** True if getTeammates() returned null. */
    public Boolean teammatesNull() {
        return teammatesNull;
    }

    /** True if isTeammate(getName()) returned true. */
    public Boolean selfIsTeammate() {
        return selfIsTeammate;
    }

    /** True if isTeammate("SomeOtherRobot") returned true. */
    public Boolean enemyIsTeammate() {
        return enemyIsTeammate;
    }
}
