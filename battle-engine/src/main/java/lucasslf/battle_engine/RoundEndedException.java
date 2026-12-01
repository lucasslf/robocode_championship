package lucasslf.battle_engine;

/** Thrown on a robot thread when its round ends while it is blocked. Internal. */
final class RoundEndedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    RoundEndedException() {
        super();
    }
}
