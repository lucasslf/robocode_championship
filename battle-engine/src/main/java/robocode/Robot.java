package robocode;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.event.KeyEvent;
import java.awt.event.MouseEvent;
import java.awt.event.MouseWheelEvent;
import robocode.robotinterfaces.IAdvancedRobot;
import robocode.robotinterfaces.IBasicEvents;
import robocode.robotinterfaces.IInteractiveEvents;
import robocode.robotinterfaces.IInteractiveRobot;
import robocode.robotinterfaces.IPaintEvents;
import robocode.robotinterfaces.IPaintRobot;
import robocode.robotinterfaces.peer.IBasicRobotPeer;

/**
 * The standard robot API — the class most existing robot jars extend.
 * Every method delegates to the peer (the engine side). Blocking
 * calls (ahead, turn*, fire is not blocking) park the robot thread
 * until the engine has carried the command out over one or more
 * turns.
 *
 * <p>Method signatures match Robocode 1.9.3.9 exactly so existing
 * jars link and run. Angles in this class are degrees (0 = north,
 * positive clockwise); the peer works in radians.
 */
public class Robot extends _Robot implements IInteractiveRobot, IPaintRobot,
        robocode.robotinterfaces.IBasicEvents3, IInteractiveEvents, IPaintEvents {

    public Robot() {
    }

    @Override
    public final Runnable getRobotRunnable() {
        return this::run;
    }

    @Override
    public final IBasicEvents getBasicEventListener() {
        return this;
    }

    @Override
    public final IInteractiveEvents getInteractiveEventListener() {
        return this;
    }

    @Override
    public final IPaintEvents getPaintEventListener() {
        return this;
    }

    private IBasicRobotPeer peer() {
        if (peer == null) {
            uninitializedException();
        }
        return peer;
    }

    /** The robot's main loop. Override this. */
    public void run() {
    }

    public void ahead(double distance) {
        peer().move(distance);
    }

    public void back(double distance) {
        peer().move(-distance);
    }

    public void turnLeft(double degrees) {
        peer().turnBody(Math.toRadians(-degrees));
    }

    public void turnRight(double degrees) {
        peer().turnBody(Math.toRadians(degrees));
    }

    public void turnGunLeft(double degrees) {
        peer().turnGun(Math.toRadians(-degrees));
    }

    public void turnGunRight(double degrees) {
        peer().turnGun(Math.toRadians(degrees));
    }

    public void turnRadarLeft(double degrees) {
        if (peer() instanceof robocode.robotinterfaces.peer.IStandardRobotPeer std) {
            std.turnRadar(Math.toRadians(-degrees));
        }
    }

    public void turnRadarRight(double degrees) {
        if (peer() instanceof robocode.robotinterfaces.peer.IStandardRobotPeer std) {
            std.turnRadar(Math.toRadians(degrees));
        }
    }

    /** Waits one turn without doing anything. */
    public void doNothing() {
        peer().getCall();
    }

    public void fire(double power) {
        peer().fire(power);
    }

    public Bullet fireBullet(double power) {
        return peer().fire(power);
    }

    public void scan() {
        peer().rescan();
    }

    public void stop() {
        if (peer() instanceof robocode.robotinterfaces.peer.IStandardRobotPeer std) {
            std.stop(false);
        }
    }

    public void stop(boolean overwrite) {
        if (peer() instanceof robocode.robotinterfaces.peer.IStandardRobotPeer std) {
            std.stop(overwrite);
        }
    }

    public void resume() {
        if (peer() instanceof robocode.robotinterfaces.peer.IStandardRobotPeer std) {
            std.resume();
        }
    }

    public double getBattleFieldWidth() {
        return peer().getBattleFieldWidth();
    }

    public double getBattleFieldHeight() {
        return peer().getBattleFieldHeight();
    }

    public double getHeading() {
        return Math.toDegrees(peer().getBodyHeading());
    }

    /** @deprecated use {@link #getWidth()} — kept for compatibility. */
    @Deprecated
    public double getHeight() {
        return getWidth();
    }

    public double getWidth() {
        return peer().getRobotSize();
    }

    public String getName() {
        return peer().getName();
    }

    public double getX() {
        return peer().getX();
    }

    public double getY() {
        return peer().getY();
    }

    public double getGunCoolingRate() {
        return peer().getGunCoolingRate();
    }

    public double getGunHeading() {
        return Math.toDegrees(peer().getGunHeading());
    }

    public double getGunHeat() {
        return peer().getGunHeat();
    }

    public int getNumRounds() {
        return peer().getNumRounds();
    }

    public int getSentryBorderSize() {
        return peer().getSentryBorderSize();
    }

    public int getOthers() {
        return peer().getOthers();
    }

    public int getNumSentries() {
        return peer().getNumSentries();
    }

    public double getRadarHeading() {
        return Math.toDegrees(peer().getRadarHeading());
    }

    public int getRoundNum() {
        return peer().getRoundNum();
    }

    public long getTime() {
        return peer().getTime();
    }

    public double getVelocity() {
        return peer().getVelocity();
    }

    public double getEnergy() {
        return peer().getEnergy();
    }

    public double getDistanceRemaining() {
        return peer().getDistanceRemaining();
    }

    public void setAdjustGunForRobotTurn(boolean independent) {
        if (peer() instanceof robocode.robotinterfaces.peer.IStandardRobotPeer std) {
            std.setAdjustGunForBodyTurn(independent);
        }
    }

    public void setAdjustRadarForRobotTurn(boolean independent) {
        if (peer() instanceof robocode.robotinterfaces.peer.IStandardRobotPeer std) {
            std.setAdjustRadarForBodyTurn(independent);
        }
    }

    public void setAdjustRadarForGunTurn(boolean independent) {
        if (peer() instanceof robocode.robotinterfaces.peer.IStandardRobotPeer std) {
            std.setAdjustRadarForGunTurn(independent);
        }
    }

    public void setColors(Color bodyColor, Color gunColor, Color radarColor) {
        peer().setBodyColor(bodyColor);
        peer().setGunColor(gunColor);
        peer().setRadarColor(radarColor);
    }

    public void setColors(Color bodyColor, Color gunColor, Color radarColor,
                          Color bulletColor, Color scanColor) {
        peer().setBodyColor(bodyColor);
        peer().setGunColor(gunColor);
        peer().setRadarColor(radarColor);
        peer().setBulletColor(bulletColor);
        peer().setScanColor(scanColor);
    }

    public void setAllColors(Color color) {
        peer().setBodyColor(color);
        peer().setGunColor(color);
        peer().setRadarColor(color);
        peer().setBulletColor(color);
        peer().setScanColor(color);
    }

    public void setBodyColor(Color color) {
        peer().setBodyColor(color);
    }

    public void setGunColor(Color color) {
        peer().setGunColor(color);
    }

    public void setRadarColor(Color color) {
        peer().setRadarColor(color);
    }

    public void setBulletColor(Color color) {
        peer().setBulletColor(color);
    }

    public void setScanColor(Color color) {
        peer().setScanColor(color);
    }

    public Graphics2D getGraphics() {
        return peer().getGraphics();
    }

    public void setDebugProperty(String key, String value) {
        peer().setDebugProperty(key, value);
    }

    // ---- Event handlers: empty defaults; robots override the ones they use. ----

    public void onBulletHit(BulletHitEvent event) {
    }

    public void onBulletHitBullet(BulletHitBulletEvent event) {
    }

    public void onBulletMissed(BulletMissedEvent event) {
    }

    public void onDeath(DeathEvent event) {
    }

    public void onHitByBullet(HitByBulletEvent event) {
    }

    public void onHitRobot(HitRobotEvent event) {
    }

    public void onHitWall(HitWallEvent event) {
    }

    public void onRobotDeath(RobotDeathEvent event) {
    }

    public void onScannedRobot(ScannedRobotEvent event) {
    }

    public void onWin(WinEvent event) {
    }

    public void onRoundEnded(RoundEndedEvent event) {
    }

    public void onBattleEnded(BattleEndedEvent event) {
    }

    public void onStatus(StatusEvent event) {
    }

    public void onPaint(Graphics2D g) {
    }

    public void onKeyPressed(KeyEvent event) {
    }

    public void onKeyReleased(KeyEvent event) {
    }

    public void onKeyTyped(KeyEvent event) {
    }

    public void onMouseClicked(MouseEvent event) {
    }

    public void onMouseEntered(MouseEvent event) {
    }

    public void onMouseExited(MouseEvent event) {
    }

    public void onMousePressed(MouseEvent event) {
    }

    public void onMouseReleased(MouseEvent event) {
    }

    public void onMouseMoved(MouseEvent event) {
    }

    public void onMouseDragged(MouseEvent event) {
    }

    public void onMouseWheelMoved(MouseWheelEvent event) {
    }

    // Used by AdvancedRobot's getDistanceRemaining etc. via the peer.
    double getGunTurnRemaining() {
        return peer().getGunTurnRemaining();
    }

    double getRadarTurnRemaining() {
        return peer().getRadarTurnRemaining();
    }

    double getBodyTurnRemaining() {
        return peer().getBodyTurnRemaining();
    }
}
