package lucasslf.battle_engine;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import lucasslf.battle_engine.recording.JsonLinesRecordingWriter;
import lucasslf.battle_engine.recording.RecordingWriter;

/**
 * CLI entry point: run one battle between robot jars and print the
 * {@link BattleResult} lines (the exact format the old
 * robocode-battle-runner printed; battle-service maps the same shape
 * onto the BattleFinished payload).
 *
 * <pre>
 * java lucasslf.battle_engine.DemoBattle &lt;battleId&gt; &lt;robotJar1&gt; [&lt;robotJar2&gt; ...]
 *     [--seed N] [--rounds N] [--width N] [--height N]
 *     [--max-turns N] [--recording file.jsonl]
 * </pre>
 *
 * With no {@code --recording}, the recording is discarded (the
 * results are still printed). Exit code 0 on a completed battle,
 * 1 on bad arguments, 2 on a battle error.
 */
public final class DemoBattle {

    private DemoBattle() {
    }

    public static void main(String[] args) {
        try {
            run(args);
        } catch (IllegalArgumentException e) {
            System.err.println("usage: DemoBattle <battleId> <robotJar1> [<robotJar2> ...] "
                    + "[--seed N] [--rounds N] [--width N] [--height N] "
                    + "[--max-turns N] [--recording file.jsonl]");
            System.err.println("error: " + e.getMessage());
            System.exit(1);
        } catch (Exception e) {
            System.err.println("battle failed: " + e);
            e.printStackTrace(System.err);
            System.exit(2);
        }
    }

    private static void run(String[] args) throws Exception {
        List<String> jars = new ArrayList<>();
        UUID battleId = null;
        BattleConfig.Builder config = BattleConfig.builder();
        Path recordingPath = null;

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "--seed" -> config.seed(Long.parseLong(next(args, ++i, "--seed")));
                case "--rounds" -> config.rounds(Integer.parseInt(next(args, ++i, "--rounds")));
                case "--width" -> config.battlefieldWidth(Integer.parseInt(next(args, ++i, "--width")));
                case "--height" -> config.battlefieldHeight(Integer.parseInt(next(args, ++i, "--height")));
                case "--max-turns" -> config.maxTurnsPerRound(Integer.parseInt(next(args, ++i, "--max-turns")));
                case "--recording" -> recordingPath = Path.of(next(args, ++i, "--recording"));
                default -> {
                    if (arg.startsWith("--")) {
                        throw new IllegalArgumentException("unknown option: " + arg);
                    }
                    if (battleId == null) {
                        battleId = UUID.fromString(arg);
                    } else {
                        jars.add(arg);
                    }
                }
            }
        }
        if (battleId == null || jars.isEmpty()) {
            throw new IllegalArgumentException("need a battleId and at least one robot jar");
        }

        List<RobotSpec> specs = new ArrayList<>();
        for (String jar : jars) {
            specs.add(RobotSpec.fromJar(Path.of(jar)));
        }

        RecordingWriter recording = recordingPath == null
                ? new RecordingWriter() {
                    @Override
                    public void writeEvent(String json) {
                    }

                    @Override
                    public void close() {
                    }
                }
                : new JsonLinesRecordingWriter(recordingPath);

        try (recording) {
            BattleEngine engine = new BattleEngine(battleId, config.build(), recording);
            List<BattleResult> results = engine.runBattle(specs);
            for (BattleResult result : results) {
                System.out.println(result);
            }
        }
    }

    private static String next(String[] args, int i, String option) {
        if (i >= args.length) {
            throw new IllegalArgumentException(option + " needs a value");
        }
        return args[i];
    }
}
