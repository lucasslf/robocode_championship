package robocode.robotinterfaces.peer;

import java.awt.Color;
import java.awt.Graphics2D;
import robocode.Bullet;

/**
 * The engine side of the robot API: every method a robot base class
 * calls goes through here. This is the clean engine/robot boundary —
 * the engine never touches robot internals and robots never touch
 * engine internals; everything crosses as state-in / commands-out.
 */
public interface IBasicRobotPeer {
    String getName();

    long getTime();

    double getEnergy();

    double getX();

    double getY();

    double getVelocity();

    double getBodyHeading();

    double getGunHeading();

    double getRadarHeading();

    double getGunHeat();

    double getBattleFieldWidth();

    double getBattleFieldHeight();

    int getOthers();

    int getNumSentries();

    int getNumRounds();

    int getRoundNum();

    int getSentryBorderSize();

    double getGunCoolingRate();

    double getDistanceRemaining();

    /** Robot width/height in battlefield units (36 in Robocode). */
    double getRobotSize();

    double getBodyTurnRemaining();

    double getGunTurnRemaining();

    double getRadarTurnRemaining();

    void execute();

    void move(double distance);

    void turnBody(double radians);

    void turnGun(double radians);

    Bullet fire(double power);

    Bullet setFire(double power);

    void setBodyColor(Color color);

    void setGunColor(Color color);

    void setRadarColor(Color color);

    void setBulletColor(Color color);

    void setScanColor(Color color);

    /** Wait for the next turn boundary (Robot.doNothing() uses this). */
    void getCall();

    void setCall();

    Graphics2D getGraphics();

    void setDebugProperty(String key, String value);

    void rescan();
}
