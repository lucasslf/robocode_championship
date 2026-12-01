package lucasslf.battle_engine.test;

import robocode.AdvancedRobot;

/**
 * Turn-order test victim: patrols back and forth at max velocity 2
 * while firing a power-3 bullet whenever the gun is cool. Wall hits
 * at velocity 2 deal no damage (max(2*0.5-1, 0) = 0), so the only
 * thing that drains it is its own firing: each shot costs 3 energy,
 * so it drains itself from 100 to 1 energy in ~33 shots (~530 turns)
 * and can then be killed by a single power-1 bullet. It translates
 * on every turn, so the turn on which it dies by bullet pins the
 * turn order: with bullets before robots it dies at its pre-move
 * position (its recorded position on the death turn equals the
 * previous turn's); with robots before bullets it moves first and
 * dies ~2 px further along its patrol. Used with SniperRobot.
 */
public class DrainerRobot extends AdvancedRobot {

    @Override
    public void run() {
        setMaxVelocity(2);
        double leg = 30;
        setAhead(leg);
        while (true) {
            fire(3);
            execute();
            if (getDistanceRemaining() == 0) {
                leg = -leg;
                setAhead(leg);
            }
        }
    }
}
