package robocode;

/**
 * Intermediate base for {@link Robot} and {@link AdvancedRobot}
 * (mirrors Robocode's internal _Robot). The image-name methods and
 * life/battle counters are kept for binary compatibility; the engine
 * does not render robots, so image names are stored and ignored.
 */
public abstract class _Robot extends _RobotBase {

    private String robotImageName;
    private String gunImageName;
    private String radarImageName;

    _Robot() {
    }

    /** Current gun charge (1 = fully cooled). Provisional: derived from gun heat. */
    public double getGunCharge() {
        if (peer == null) {
            uninitializedException();
        }
        double heat = peer.getGunHeat();
        return heat <= 0 ? 1.0 : 0.0;
    }

    /** Remaining life (energy) of this robot. */
    public double getLife() {
        if (peer == null) {
            uninitializedException();
        }
        return peer.getEnergy();
    }

    public int getNumBattles() {
        return 1;
    }

    public int getBattleNum() {
        return 0;
    }

    public void setInterruptible(boolean interruptible) {
        if (peer == null) {
            uninitializedException();
        }
        if (peer instanceof robocode.robotinterfaces.peer.IAdvancedRobotPeer adv) {
            adv.setInterruptible(interruptible);
        }
    }

    public String getGunImageName() {
        return gunImageName;
    }

    public void setGunImageName(String imageName) {
        this.gunImageName = imageName;
    }

    public void setRadarImageName(String imageName) {
        this.radarImageName = imageName;
    }

    public void setRobotImageName(String imageName) {
        this.robotImageName = imageName;
    }

    public String getRadarImageName() {
        return radarImageName;
    }

    public String getRobotImageName() {
        return robotImageName;
    }
}
