package lucasslf.battle_engine;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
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
 *     [--seed-stdin] [--rounds N] [--width N] [--height N]
 *     [--max-turns N] [--recording file.jsonl]
 * </pre>
 *
 * <p>The battle seed is secret and is never accepted on argv (a
 * robot could read it from {@code /proc/self/cmdline}) or the
 * environment. With {@code --seed-stdin} the supervisor writes one
 * decimal seed line to this process's stdin pipe; it is read
 * (bounded), then stdin is closed and {@code System.in} replaced
 * with an empty stream before any robot jar is loaded, so robot
 * code cannot read the seed — or anything else — from stdin.
 * Without the flag a fresh {@code SecureRandom} seed is used and
 * stdin is still closed/replaced before robots load. A missing or
 * malformed seed line exits 1 without echoing the value.
 *
 * <p>With no {@code --recording}, the recording is discarded (the
 * results are still printed). Exit code 0 on a completed battle,
 * 1 on bad arguments, 2 on a battle error.
 *
 * <p>The real stdout/stderr are reserved for the engine before
 * any robot code runs ({@link RobotOutputGuard}, issue #149):
 * robot {@code System.out}/{@code System.err} writes route to the
 * robot's console capture, so a fake {@code BattleResult} line, a
 * closed stream, or a forged fault marker cannot reach the
 * supervisor. Results and errors print to the saved real streams;
 * robot-context markers on the real stderr let the supervisor
 * attribute a load/constructor hang or crash to the culprit alone.
 */
public final class DemoBattle {

    /**
     * Bound on the seed line: a signed 64-bit decimal needs at most
     * 20 characters; 32 leaves slack for surrounding whitespace/CR
     * while keeping the read finite whatever the pipe contains.
     */
    private static final int MAX_SEED_LINE_BYTES = 32;

    private DemoBattle() {
    }

    public static void main(String[] args) {
        // Reserve the real streams for the engine for the whole
        // process lifetime (never restored: a zombie robot thread
        // must not regain them after the battle).
        RobotOutputGuard guard = RobotOutputGuard.install(true);
        try {
            run(args, guard);
            // Exit explicitly (issue #156): a non-daemon thread a
            // robot managed to start (waived Thread, AWT EDT) must
            // not hang a completed, recorded battle until the
            // supervisor deadline kills it into a double forfeit.
            guard.realOut.flush();
            System.exit(0);
        } catch (IllegalArgumentException e) {
            guard.realErr.println("usage: DemoBattle <battleId> <robotJar1> [<robotJar2> ...] "
                    + "[--seed-stdin] [--rounds N] [--width N] [--height N] "
                    + "[--max-turns N] [--recording file.jsonl]");
            guard.realErr.println("error: " + e.getMessage());
            System.exit(1);
        } catch (Exception e) {
            // RobotFaultException messages carry the structured
            // ROBOT_FAULT marker the supervisor attributes from.
            guard.realErr.println("battle failed: " + e);
            e.printStackTrace(guard.realErr);
            System.exit(2);
        }
    }

    private static void run(String[] args, RobotOutputGuard guard)
            throws Exception {
        List<String> jars = new ArrayList<>();
        UUID battleId = null;
        BattleConfig.Builder config = BattleConfig.builder();
        Path recordingPath = null;
        boolean seedStdin = false;

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                // No --seed option: argv is robot-readable
                // (/proc/self/cmdline). The seed arrives only via
                // the stdin pipe, read below before robots load.
                case "--seed-stdin" -> {
                    if (seedStdin) {
                        throw new IllegalArgumentException("duplicate --seed-stdin");
                    }
                    seedStdin = true;
                }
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

        // Seed first, robots second: read the seed line (if any),
        // then close stdin and replace System.in with an empty
        // stream — in both cases before any robot jar is loaded,
        // so robot code can never read the seed from stdin.
        if (seedStdin) {
            config.seed(readSeedFromStdin());
        } else {
            sealStdin();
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
                guard.realOut.println(result);
            }
            guard.realOut.flush();
        }
    }

    /**
     * Reads one bounded decimal seed line from stdin, then seals
     * stdin (see {@link #sealStdin()}) whether the line was valid
     * or not. Missing/malformed input is an
     * {@link IllegalArgumentException} (exit 1 in main) whose
     * message never echoes the value read.
     */
    private static long readSeedFromStdin() {
        InputStream in = System.in;
        byte[] buffer = new byte[MAX_SEED_LINE_BYTES];
        try {
            int length = 0;
            boolean tooLong = false;
            int c;
            while ((c = in.read()) != -1) {
                if (c == '\n') {
                    break;
                }
                if (length >= MAX_SEED_LINE_BYTES) {
                    tooLong = true;
                    break;
                }
                buffer[length++] = (byte) c;
            }
            String text = new String(buffer, 0, length,
                    StandardCharsets.US_ASCII).trim();
            if (tooLong || text.isEmpty()) {
                throw new IllegalArgumentException(
                        "--seed-stdin requires one decimal seed line on stdin");
            }
            try {
                return Long.parseLong(text);
            } catch (NumberFormatException e) {
                // Never echo the value: it may be (near-)the seed.
                throw new IllegalArgumentException(
                        "--seed-stdin requires one decimal seed line on stdin");
            }
        } catch (IOException e) {
            throw new IllegalArgumentException(
                    "--seed-stdin: could not read seed from stdin");
        } finally {
            Arrays.fill(buffer, (byte) 0);
            sealStdin(in);
        }
    }

    /** Closes stdin and replaces {@code System.in} with an empty stream. */
    private static void sealStdin() {
        sealStdin(System.in);
    }

    private static void sealStdin(InputStream in) {
        System.setIn(new ByteArrayInputStream(new byte[0]));
        try {
            in.close();
        } catch (IOException ignored) {
            // Already replaced; nothing robot-visible remains.
        }
    }

    private static String next(String[] args, int i, String option) {
        if (i >= args.length) {
            throw new IllegalArgumentException(option + " needs a value");
        }
        return args[i];
    }
}
