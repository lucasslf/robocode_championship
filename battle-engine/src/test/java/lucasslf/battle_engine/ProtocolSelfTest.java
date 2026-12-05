package lucasslf.battle_engine;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import lucasslf.battle_engine.protocol.FrameCodec;
import lucasslf.battle_engine.protocol.Hello;
import lucasslf.battle_engine.protocol.Intent;
import lucasslf.battle_engine.protocol.IntentGate;
import lucasslf.battle_engine.protocol.Phase2Gate;
import lucasslf.battle_engine.protocol.ProtocolCodec;
import lucasslf.battle_engine.protocol.ProtocolVersion;
import lucasslf.battle_engine.protocol.ProtocolViolationException;
import lucasslf.battle_engine.protocol.TurnFrame;

/**
 * Phase 2 slice 1 conformance tests (docs/phase2-design.md section
 * 10): golden frames, malformed-frame corpus, framing caps,
 * intent-gate rules, and a deterministic mutation fuzz over the
 * intent decoder. Plain-Java like {@link EngineSelfTest}, which
 * calls {@link #runAll()}; also runnable standalone.
 *
 * <p>These tests pin the protocol surface only. Nothing here runs a
 * battle, and passing them is not a trust claim: the strict
 * anti-cheat gate stays closed until per-robot sandboxing lands
 * (design section 10, slices 2-3).
 *
 * <p>The protocol surface is behind the {@code PHASE2_ROBOTS_ENABLED}
 * kill-switch (default off, {@link Phase2Gate}), so the conformance
 * checks below need it on in this process — {@code build.sh} sets it
 * for the self-test run only. The gate checks themselves spawn child
 * JVMs with the variable unset/false/invalid/true and probe the
 * public entry points in each, so the off state is tested as a real
 * process environment, not simulated in-process.
 */
public final class ProtocolSelfTest {

    private static int failures;

    private ProtocolSelfTest() {
    }

    public static void main(String[] args) {
        if (args.length == 1
                && "--phase2-gate-probe".equals(args[0])) {
            System.exit(runPhase2GateProbe());
        }
        System.exit(runAll() == 0 ? 0 : 1);
    }

    static int runAll() {
        failures = 0;
        try {
            testPhase2GateParsing();
            testPhase2GateEnvSubprocess();
            if (!Phase2Gate.enabled()) {
                // Fail loudly instead of silently skipping the
                // conformance checks: CI must not go green with
                // the protocol surface untested because the flag
                // was lost from build.sh.
                check("phase2 conformance runs with "
                        + Phase2Gate.ENV_VAR + "=true in this "
                        + "process (build.sh sets it; standalone: "
                        + Phase2Gate.ENV_VAR + "=true java ... "
                        + "ProtocolSelfTest)", false);
                System.out.println("ProtocolSelfTest: " + failures
                        + " CHECK(S) FAILED");
                return failures;
            }
            testGoldenTurnFrame();
            testGoldenIntentFrame();
            testGoldenHelloFrames();
            testPresenceSemantics();
            testDoubleRoundTripBitIdentical();
            testFraming();
            testMalformedIntentCorpus();
            testMalformedTurnCorpus();
            testCosmeticBounds();
            testIntentGate();
            testScanAssistGate();
            testVersionNegotiation();
            testMutationFuzz();
        } catch (Exception e) {
            failures++;
            System.out.println("FAIL - protocol self-test threw: " + e);
            e.printStackTrace(System.out);
        }
        System.out.println(failures == 0
                ? "ProtocolSelfTest: ALL CHECKS PASSED"
                : "ProtocolSelfTest: " + failures + " CHECK(S) FAILED");
        return failures;
    }

    // --- Phase 2 kill-switch -----------------------------------------

    private static void testPhase2GateParsing() {
        check("phase2 gate env var name",
                "PHASE2_ROBOTS_ENABLED".equals(Phase2Gate.ENV_VAR));
        check("phase2 gate: unset/empty/false-ish/invalid stay off",
                !Phase2Gate.enabledFrom(Map.of())
                        && !Phase2Gate.enabledFrom(
                                Map.of(Phase2Gate.ENV_VAR, ""))
                        && !Phase2Gate.enabledFrom(
                                Map.of(Phase2Gate.ENV_VAR, "false"))
                        && !Phase2Gate.enabledFrom(
                                Map.of(Phase2Gate.ENV_VAR, "0"))
                        && !Phase2Gate.enabledFrom(
                                Map.of(Phase2Gate.ENV_VAR, "no"))
                        && !Phase2Gate.enabledFrom(
                                Map.of(Phase2Gate.ENV_VAR, "off"))
                        && !Phase2Gate.enabledFrom(
                                Map.of(Phase2Gate.ENV_VAR, "maybe"))
                        && !Phase2Gate.enabledFrom(
                                Map.of(Phase2Gate.ENV_VAR, "2")));
        check("phase2 gate: true/1/yes/on enable (trimmed, any case)",
                Phase2Gate.enabledFrom(
                        Map.of(Phase2Gate.ENV_VAR, "true"))
                        && Phase2Gate.enabledFrom(
                                Map.of(Phase2Gate.ENV_VAR, " TRUE "))
                        && Phase2Gate.enabledFrom(
                                Map.of(Phase2Gate.ENV_VAR, "1"))
                        && Phase2Gate.enabledFrom(
                                Map.of(Phase2Gate.ENV_VAR, "yes"))
                        && Phase2Gate.enabledFrom(
                                Map.of(Phase2Gate.ENV_VAR, "on")));
    }

    /**
     * The kill-switch as a real process environment: child JVMs
     * probe every category of public Phase 2 entry point with the
     * variable unset (the production default), explicitly false,
     * invalid, and true. Off must block all of them; on must allow
     * all of them.
     */
    private static void testPhase2GateEnvSubprocess() throws Exception {
        check("phase2 gate: unset blocks every entry point",
                phase2GateProbe(null).equals(
                        "blocked=10 allowed=0 enabled=false"));
        check("phase2 gate: false blocks every entry point",
                phase2GateProbe("false").equals(
                        "blocked=10 allowed=0 enabled=false"));
        check("phase2 gate: invalid value fails closed",
                phase2GateProbe("maybe").equals(
                        "blocked=10 allowed=0 enabled=false"));
        check("phase2 gate: true allows every entry point",
                phase2GateProbe("true").equals(
                        "blocked=0 allowed=10 enabled=true"));
    }

    /** Runs the probe in a child JVM; {@code null} unsets the var. */
    private static String phase2GateProbe(String value)
            throws Exception {
        String java = Path.of(System.getProperty("java.home"),
                "bin", "java").toString();
        ProcessBuilder builder = new ProcessBuilder(java, "-cp",
                System.getProperty("java.class.path"),
                ProtocolSelfTest.class.getName(),
                "--phase2-gate-probe");
        builder.redirectErrorStream(true);
        if (value == null) {
            builder.environment().remove(Phase2Gate.ENV_VAR);
        } else {
            builder.environment().put(Phase2Gate.ENV_VAR, value);
        }
        Process process = builder.start();
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            return "probe timed out";
        }
        String output = new String(
                process.getInputStream().readAllBytes(),
                StandardCharsets.UTF_8).strip();
        return process.exitValue() == 0 ? output
                : "probe exit " + process.exitValue() + ": " + output;
    }

    /**
     * Child-JVM probe: tries one call per public Phase 2 entry
     * point category and reports how many the kill-switch blocked
     * vs allowed. Any other failure counts as neither, so the
     * parent check fails on the mismatch.
     */
    private static int runPhase2GateProbe() {
        int[] counts = {0, 0}; // blocked, allowed
        probe(counts, () -> ProtocolCodec.encodeReady());
        probe(counts, () -> ProtocolCodec.decodeReady(
                "{\"type\":\"ready\"}"));
        probe(counts, () -> ProtocolCodec.peekType(
                "{\"type\":\"ready\"}"));
        probe(counts, () -> ProtocolCodec.encodeIntent(
                Intent.empty(1, "nonce")));
        probe(counts, () -> FrameCodec.encodeUtf8("{}"));
        probe(counts, () -> FrameCodec.decodeUtf8(
                "{}".getBytes(StandardCharsets.UTF_8)));
        probe(counts, () -> FrameCodec.writeFrame(
                new ByteArrayOutputStream(),
                "{}".getBytes(StandardCharsets.UTF_8),
                FrameCodec.MAX_ROBOT_FRAME_BYTES));
        probe(counts, () -> FrameCodec.readFrame(
                new ByteArrayInputStream(new byte[] {
                        0, 0, 0, 2, '{', '}'}),
                FrameCodec.MAX_ROBOT_FRAME_BYTES));
        probe(counts, () -> new IntentGate());
        probe(counts, () -> ProtocolVersion.negotiate(
                List.of(ProtocolVersion.CURRENT),
                List.of(ProtocolVersion.CURRENT)));
        System.out.println("blocked=" + counts[0]
                + " allowed=" + counts[1]
                + " enabled=" + Phase2Gate.enabled());
        return 0;
    }

    private interface ProbeCall {
        void run() throws Exception;
    }

    private static void probe(int[] counts, ProbeCall call) {
        try {
            call.run();
            counts[1]++;
        } catch (IllegalStateException e) {
            if (e.getMessage() != null
                    && e.getMessage().contains(Phase2Gate.ENV_VAR)) {
                counts[0]++;
            } else {
                System.out.println("unexpected ISE: " + e);
            }
        } catch (Exception e) {
            System.out.println("unexpected failure: " + e);
        }
    }

    // --- golden frames ------------------------------------------------

    private static TurnFrame goldenTurn() {
        Map<String, Object> scanned = new LinkedHashMap<>();
        scanned.put("name", "sample.Tracker 1.0");
        scanned.put("energy", 71.0);
        scanned.put("bearing", 0.03);
        scanned.put("distance", 212.4);
        scanned.put("heading", -1.2);
        scanned.put("velocity", 5.0);
        scanned.put("sentry", false);
        return new TurnFrame(412, "0123456789abcdef", 2, 137,
                new TurnFrame.Status(84.2, 401.5, 288.0, 1.5708,
                        1.5708, 1.5708, 8.0, 0.0, 0.12, -0.4, 53.0,
                        0.0, 1, 0, 2, 10),
                List.of(new TurnFrame.Event("scanned", 137, scanned)));
    }

    private static void testGoldenTurnFrame() throws Exception {
        String expected = "{\"type\":\"turn\",\"seq\":412,"
                + "\"nonce\":\"0123456789abcdef\",\"round\":2,"
                + "\"turn\":137,\"status\":{\"energy\":84.2,"
                + "\"x\":401.5,\"y\":288.0,\"heading\":1.5708,"
                + "\"gunHeading\":1.5708,\"radarHeading\":1.5708,"
                + "\"velocity\":8.0,\"bodyTurnRemaining\":0.0,"
                + "\"gunTurnRemaining\":0.12,"
                + "\"radarTurnRemaining\":-0.4,"
                + "\"distanceRemaining\":53.0,\"gunHeat\":0.0,"
                + "\"others\":1,\"numSentries\":0,\"roundNum\":2,"
                + "\"numRounds\":10},\"events\":[{\"type\":\"scanned\","
                + "\"time\":137,\"name\":\"sample.Tracker 1.0\","
                + "\"energy\":71.0,\"bearing\":0.03,"
                + "\"distance\":212.4,\"heading\":-1.2,"
                + "\"velocity\":5.0,\"sentry\":false}]}";
        String encoded = ProtocolCodec.encodeTurn(goldenTurn());
        check("golden turn frame encodes byte-for-byte",
                encoded.equals(expected));
        TurnFrame decoded = ProtocolCodec.decodeTurn(expected);
        check("golden turn frame decodes and re-encodes identically",
                ProtocolCodec.encodeTurn(decoded).equals(expected));
        check("turn peekType", "turn".equals(
                ProtocolCodec.peekType(expected)));
    }

    private static void testGoldenIntentFrame() throws Exception {
        Intent intent = new Intent(412, "0123456789abcdef",
                100.0, 0.5, null, -6.2832,
                new Intent.Fire(2.0, Intent.FireMode.GUN),
                null, null, true, null, null, 8.0, null, false,
                Map.of("body", "#3366ff"),
                List.of(Map.of("op", "line", "x1", 0.0, "y1", 0.0,
                        "x2", 10.0, "y2", 10.0, "color", "#ff0000")),
                Map.of("target", "locked"));
        String expected = "{\"type\":\"intent\",\"seq\":412,"
                + "\"nonce\":\"0123456789abcdef\",\"move\":100.0,"
                + "\"turnBody\":0.5,\"turnRadar\":-6.2832,"
                + "\"fire\":{\"power\":2.0,\"mode\":\"gun\"},"
                + "\"adjustGunForBodyTurn\":true,\"maxVelocity\":8.0,"
                + "\"rescan\":false,\"colors\":{\"body\":\"#3366ff\"},"
                + "\"paint\":[{\"op\":\"line\",\"x1\":0.0,\"y1\":0.0,"
                + "\"x2\":10.0,\"y2\":10.0,\"color\":\"#ff0000\"}],"
                + "\"debug\":{\"target\":\"locked\"}}";
        check("golden intent frame encodes byte-for-byte",
                ProtocolCodec.encodeIntent(intent).equals(expected));
        Intent decoded = ProtocolCodec.decodeIntent(expected);
        check("golden intent decodes with presence intact",
                decoded.move() == 100.0 && decoded.turnGun() == null
                        && decoded.fire().power() == 2.0
                        && decoded.rescan() == Boolean.FALSE);
        check("golden intent re-encodes identically",
                ProtocolCodec.encodeIntent(decoded).equals(expected));
    }

    private static void testGoldenHelloFrames() throws Exception {
        Hello.EngineHello engine = new Hello.EngineHello(
                List.of(ProtocolVersion.CURRENT), "sample.Tracker 1.0",
                new Hello.Config(800, 600, 10, 0.1, 36.0, 100,
                        false, 6));
        String expectedEngine = "{\"type\":\"hello\","
                + "\"protocol\":[{\"major\":1,\"minor\":0}],"
                + "\"displayName\":\"sample.Tracker 1.0\","
                + "\"config\":{\"battlefieldWidth\":800,"
                + "\"battlefieldHeight\":600,\"rounds\":10,"
                + "\"gunCoolingRate\":0.1,\"robotSize\":36.0,"
                + "\"sentryBorderSize\":100,\"hideEnemyNames\":false,"
                + "\"turnBudgetMillis\":6}}";
        check("golden engine hello encodes byte-for-byte",
                ProtocolCodec.encodeEngineHello(engine)
                        .equals(expectedEngine));
        check("engine hello round-trips",
                ProtocolCodec.decodeEngineHello(expectedEngine)
                        .equals(engine));

        Hello.RobotHello robot = new Hello.RobotHello(
                ProtocolVersion.CURRENT, "shim-1.0");
        String expectedRobot = "{\"type\":\"hello\","
                + "\"protocol\":{\"major\":1,\"minor\":0},"
                + "\"sdkVersion\":\"shim-1.0\"}";
        check("golden robot hello encodes byte-for-byte",
                ProtocolCodec.encodeRobotHello(robot)
                        .equals(expectedRobot));
        check("robot hello round-trips",
                ProtocolCodec.decodeRobotHello(expectedRobot)
                        .equals(robot));

        ProtocolCodec.decodeReady(ProtocolCodec.encodeReady());
        ProtocolCodec.decodeShutdown(ProtocolCodec.encodeShutdown());
        check("ready/shutdown round-trip", true);
        expectViolation("ready with unknown field rejected",
                () -> ProtocolCodec.decodeReady(
                        "{\"type\":\"ready\",\"seed\":42}"));
    }

    // --- semantics ------------------------------------------------------

    private static void testPresenceSemantics() throws Exception {
        Intent empty = Intent.empty(7, "nonce-7");
        check("empty intent encodes no command fields",
                ProtocolCodec.encodeIntent(empty).equals(
                        "{\"type\":\"intent\",\"seq\":7,"
                                + "\"nonce\":\"nonce-7\"}"));
        Intent zeroMove = ProtocolCodec.decodeIntent(
                "{\"type\":\"intent\",\"seq\":7,\"nonce\":\"n\","
                        + "\"move\":0}");
        check("present zero move is a value, not absence",
                zeroMove.move() != null && zeroMove.move() == 0.0
                        && zeroMove.turnBody() == null);
        expectViolation("stop and resume both true rejected",
                () -> ProtocolCodec.decodeIntent(
                        "{\"type\":\"intent\",\"seq\":1,\"nonce\":\"n\","
                                + "\"stop\":true,\"resume\":true}"));
    }

    private static void testDoubleRoundTripBitIdentical()
            throws Exception {
        double awkward = Math.PI / 7.0;
        TurnFrame frame = new TurnFrame(1, "n", 0, 0,
                new TurnFrame.Status(awkward, awkward, awkward,
                        awkward, awkward, awkward, awkward, awkward,
                        awkward, awkward, awkward, awkward, 1, 0, 0, 1),
                List.of());
        TurnFrame decoded = ProtocolCodec.decodeTurn(
                ProtocolCodec.encodeTurn(frame));
        check("status doubles round-trip bit-identically",
                Double.doubleToRawLongBits(decoded.status().x())
                        == Double.doubleToRawLongBits(awkward));
    }

    private static void testFraming() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        FrameCodec.writeFrame(out, FrameCodec.encodeUtf8("{\"a\":1}"),
                FrameCodec.MAX_ROBOT_FRAME_BYTES);
        byte[] framed = out.toByteArray();
        check("frame prefix is 4-byte big-endian length",
                framed.length == 11 && framed[0] == 0 && framed[1] == 0
                        && framed[2] == 0 && framed[3] == 7);
        ByteArrayInputStream in = new ByteArrayInputStream(framed);
        check("frame round-trips",
                "{\"a\":1}".equals(FrameCodec.decodeUtf8(FrameCodec
                        .readFrame(in, FrameCodec.MAX_ROBOT_FRAME_BYTES))));
        check("clean EOF at frame boundary reads null",
                FrameCodec.readFrame(in,
                        FrameCodec.MAX_ROBOT_FRAME_BYTES) == null);

        // Over-cap prefix with no payload behind it: must reject on
        // the prefix alone, before allocating or reading on.
        byte[] overCap = {0x7f, (byte) 0xff, (byte) 0xff, (byte) 0xff};
        expectViolation("over-cap length prefix rejected pre-allocation",
                () -> FrameCodec.readFrame(
                        new ByteArrayInputStream(overCap),
                        FrameCodec.MAX_ROBOT_FRAME_BYTES));
        expectViolation("truncated length prefix rejected",
                () -> FrameCodec.readFrame(
                        new ByteArrayInputStream(new byte[] {0, 0}),
                        FrameCodec.MAX_ROBOT_FRAME_BYTES));
        expectViolation("truncated payload rejected",
                () -> FrameCodec.readFrame(new ByteArrayInputStream(
                        new byte[] {0, 0, 0, 5, 'a', 'b'}),
                        FrameCodec.MAX_ROBOT_FRAME_BYTES));
        expectViolation("invalid UTF-8 rejected",
                () -> FrameCodec.decodeUtf8(
                        new byte[] {(byte) 0xc3, 0x28}));
    }

    // --- malformed corpus -----------------------------------------------

    private static void testMalformedIntentCorpus() {
        String base = "\"type\":\"intent\",\"seq\":1,\"nonce\":\"n\"";
        List<String> corpus = List.of(
                "",
                "not json",
                "[]",
                "{}",
                "{\"type\":\"turn\",\"seq\":1,\"nonce\":\"n\"}",
                "{" + base + ",\"unknownField\":1}",
                "{" + base + ",\"move\":1,\"move\":2}", // duplicate key
                "{\"type\":\"intent\",\"seq\":1.0,\"nonce\":\"n\"}",
                "{\"type\":\"intent\",\"seq\":-1,\"nonce\":\"n\"}",
                "{\"type\":\"intent\",\"nonce\":\"n\"}",
                "{\"type\":\"intent\",\"seq\":1}",
                "{\"type\":\"intent\",\"seq\":1,\"nonce\":\"\"}",
                "{" + base + ",\"move\":\"100\"}",
                "{" + base + ",\"move\":NaN}",
                "{" + base + ",\"move\":Infinity}",
                "{" + base + ",\"move\":1e999}",
                "{" + base + ",\"move\":01}",
                "{" + base + ",\"move\":+1}",
                "{" + base + ",\"move\":null}",
                "{" + base + ",\"rescan\":1}",
                "{" + base + ",\"fire\":{\"power\":2,\"mode\":\"gun\","
                        + "\"heading\":1.0}}", // no heading field, ever
                "{" + base + ",\"fire\":{\"power\":2}}",
                "{" + base + ",\"fire\":{\"power\":\"2\","
                        + "\"mode\":\"gun\"}}",
                "{" + base + ",\"fire\":{\"power\":2,"
                        + "\"mode\":\"sideways\"}}",
                "{" + base + ",\"fire\":[{\"power\":2,\"mode\":\"gun\"},"
                        + "{\"power\":2,\"mode\":\"gun\"}]}",
                "{" + base + ",\"colors\":{\"body\":\"red\"}}",
                "{" + base + ",\"colors\":{\"body\":\"#3366ff00\"}}",
                "{" + base + ",\"colors\":{\"hat\":\"#3366ff\"}}",
                "{" + base + ",\"paint\":[{\"op\":\"image\"}]}",
                "{" + base + ",\"paint\":[{\"op\":\"line\",\"x1\":0}]}",
                "{" + base + ",\"paint\":[{\"op\":\"line\",\"x1\":0,"
                        + "\"y1\":0,\"x2\":1,\"y2\":1,\"bogus\":1}]}",
                "{" + base + ",\"debug\":{\"k\":1}}",
                "{" + base + "} trailing",
                "{" + base + ",\"move\":" + "[".repeat(40) + "1"
                        + "]".repeat(40) + "}",
                "{\"type\":\"intent\",\"seq\":99999999999999999999,"
                        + "\"nonce\":\"n\"}",
                "{\"type\":\"intent\",\"seq\":1,\"nonce\":\"\\ud800\"}");
        for (String json : corpus) {
            expectViolation("malformed intent rejected: "
                            + abbreviate(json),
                    () -> ProtocolCodec.decodeIntent(json));
        }
    }

    private static void testMalformedTurnCorpus() throws Exception {
        String golden = ProtocolCodec.encodeTurn(goldenTurn());
        expectViolation("turn with unknown field rejected",
                () -> ProtocolCodec.decodeTurn(golden.replace(
                        "\"round\":2", "\"round\":2,\"seed\":42")));
        expectViolation("turn with unknown event type rejected",
                () -> ProtocolCodec.decodeTurn(golden.replace(
                        "\"scanned\"", "\"telepathy\"")));
        expectViolation("scanned missing required field rejected",
                () -> ProtocolCodec.decodeTurn(golden.replace(
                        "\"distance\":212.4,", "")));
        expectViolation("scanned with opponent position rejected",
                () -> ProtocolCodec.decodeTurn(golden.replace(
                        "\"sentry\":false",
                        "\"sentry\":false,\"opponentX\":10.0")));
        // Hidden names: scanned without a name is legitimate.
        String hidden = golden.replace(
                "\"name\":\"sample.Tracker 1.0\",", "");
        check("scanned without name (names hidden) accepted",
                ProtocolCodec.decodeTurn(hidden).events().size() == 1);
    }

    private static void testCosmeticBounds() throws Exception {
        StringBuilder paint = new StringBuilder(
                "{\"type\":\"intent\",\"seq\":1,\"nonce\":\"n\","
                        + "\"paint\":[");
        for (int i = 0; i < 105; i++) {
            if (i > 0) {
                paint.append(',');
            }
            // Op 101+ is deliberately invalid: excess is dropped
            // without validation, never a violation.
            paint.append(i < 100
                    ? "{\"op\":\"line\",\"x1\":0,\"y1\":0,\"x2\":1,"
                            + "\"y2\":1}"
                    : "{\"op\":\"bogus\"}");
        }
        paint.append("]}");
        Intent decoded = ProtocolCodec.decodeIntent(paint.toString());
        check("paint excess over 100 ops dropped, not a violation",
                decoded.paint().size() == 100);

        StringBuilder debug = new StringBuilder(
                "{\"type\":\"intent\",\"seq\":1,\"nonce\":\"n\","
                        + "\"debug\":{");
        for (int i = 0; i < 40; i++) {
            if (i > 0) {
                debug.append(',');
            }
            debug.append("\"k").append(i).append("\":\"")
                    .append("v".repeat(200)).append('"');
        }
        debug.append("}}");
        Intent debugDecoded = ProtocolCodec.decodeIntent(debug.toString());
        check("debug excess over 32 entries dropped, values clipped",
                debugDecoded.debug().size() == 32
                        && debugDecoded.debug().get("k0").length() == 128);
    }

    // --- gate -------------------------------------------------------------

    private static final IntentGate.TurnContext ADVANCED =
            new IntentGate.TurnContext(false, false, false);
    private static final IntentGate.TurnContext BASIC_SCAN =
            new IntentGate.TurnContext(true, true, true);

    private static void testIntentGate() throws Exception {
        IntentGate gate = new IntentGate();
        expectViolation("pre-sent intent rejected",
                () -> gate.accept(Intent.empty(1, "n1"), ADVANCED));
        gate.expect(1, "n1");
        expectViolation("nonce mismatch rejected",
                () -> gate.accept(Intent.empty(1, "guessed"), ADVANCED));
        expectViolation("seq mismatch rejected",
                () -> gate.accept(Intent.empty(2, "n1"), ADVANCED));

        Intent wild = new Intent(1, "n1", 5_000_000.0, null, null,
                null, new Intent.Fire(3.5, Intent.FireMode.GUN),
                null, null, null, null, null, 99.0, null, null,
                null, null, null);
        Intent effective = gate.accept(wild, ADVANCED);
        check("gameplay values clamped to Phase 1 bounds",
                effective.move() == 1_000_000.0
                        && effective.fire().power() == 3.0
                        && effective.maxVelocity() == 8.0);
        expectViolation("duplicate intent for same seq rejected",
                () -> gate.accept(Intent.empty(1, "n1"), ADVANCED));

        gate.expect(2, "n2");
        gate.expire(); // skipped turn
        expectViolation("late intent after expiry is stale",
                () -> gate.accept(Intent.empty(2, "n2"), ADVANCED));

        gate.expect(3, "n3");
        gate.accept(Intent.empty(3, "n3"), ADVANCED);
        gate.close();
        expectViolation("intent after close rejected",
                () -> gate.accept(Intent.empty(4, "n4"), ADVANCED));
    }

    private static void testScanAssistGate() throws Exception {
        Intent assist = new Intent(1, "n1", null, null, null, null,
                new Intent.Fire(1.0, Intent.FireMode.SCAN_ASSIST),
                null, null, null, null, null, null, null, null,
                null, null, null);
        IntentGate allowed = new IntentGate();
        allowed.expect(1, "n1");
        check("scan_assist granted when all conditions hold",
                allowed.accept(assist, BASIC_SCAN).fire().mode()
                        == Intent.FireMode.SCAN_ASSIST);

        for (IntentGate.TurnContext context : List.of(
                new IntentGate.TurnContext(false, true, true),
                new IntentGate.TurnContext(true, false, true),
                new IntentGate.TurnContext(true, true, false))) {
            IntentGate gate = new IntentGate();
            gate.expect(1, "n1");
            expectViolation("scan_assist denied when a condition fails",
                    () -> gate.accept(assist, context));
        }
    }

    private static void testVersionNegotiation() {
        check("negotiation picks highest common version",
                ProtocolVersion.negotiate(
                        List.of(new ProtocolVersion(1, 0),
                                new ProtocolVersion(1, 2),
                                new ProtocolVersion(2, 0)),
                        List.of(new ProtocolVersion(1, 0),
                                new ProtocolVersion(1, 2)))
                        .orElseThrow()
                        .equals(new ProtocolVersion(1, 2)));
        check("no common version negotiates to empty",
                ProtocolVersion.negotiate(
                        List.of(new ProtocolVersion(2, 0)),
                        List.of(ProtocolVersion.CURRENT)).isEmpty());
    }

    // --- fuzz ---------------------------------------------------------------

    /**
     * Deterministic mutation fuzz: mutated golden intents must
     * either decode as a valid intent or fail with exactly
     * {@link ProtocolViolationException} — never another exception,
     * never a hang. This is the CI fuzz corpus of design section 10
     * slice 1 in miniature; a coverage-guided fuzzer is slice 2+.
     */
    private static void testMutationFuzz() throws Exception {
        String golden = ProtocolCodec.encodeIntent(new Intent(
                412, "0123456789abcdef", 100.0, 0.5, null, -6.2832,
                new Intent.Fire(2.0, Intent.FireMode.GUN),
                null, null, true, null, null, 8.0, null, false,
                Map.of("body", "#3366ff"), null,
                Map.of("target", "locked")));
        Random random = new Random(42);
        int accepted = 0;
        int rejected = 0;
        for (int i = 0; i < 2000; i++) {
            String mutated = mutate(golden, random);
            try {
                ProtocolCodec.decodeIntent(mutated);
                accepted++;
            } catch (ProtocolViolationException expected) {
                rejected++;
            } catch (Throwable other) {
                check("mutation fuzz threw only protocol violations ("
                        + other + " on " + abbreviate(mutated) + ")",
                        false);
                return;
            }
        }
        check("mutation fuzz: 2000 mutations, " + accepted
                + " accepted / " + rejected + " rejected, no other"
                + " failures", accepted + rejected == 2000);
    }

    private static String mutate(String text, Random random) {
        StringBuilder sb = new StringBuilder(text);
        int mutations = 1 + random.nextInt(3);
        for (int i = 0; i < mutations && sb.length() > 0; i++) {
            int at = random.nextInt(sb.length());
            switch (random.nextInt(3)) {
                case 0 -> sb.setCharAt(at,
                        (char) (32 + random.nextInt(95)));
                case 1 -> sb.deleteCharAt(at);
                default -> sb.insert(at,
                        (char) (32 + random.nextInt(95)));
            }
        }
        if (random.nextInt(4) == 0 && sb.length() > 1) {
            sb.setLength(random.nextInt(sb.length()));
        }
        return sb.toString();
    }

    // --- helpers ------------------------------------------------------------

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static void expectViolation(String name,
                                        ThrowingRunnable action) {
        try {
            action.run();
            check(name, false);
        } catch (ProtocolViolationException expected) {
            check(name, true);
        } catch (Exception other) {
            check(name + " (threw " + other + " instead)", false);
        }
    }

    private static String abbreviate(String text) {
        return text.length() <= 60 ? text
                : text.substring(0, 57) + "...";
    }

    private static void check(String name, boolean ok) {
        System.out.println((ok ? "PASS" : "FAIL") + " - " + name);
        if (!ok) {
            failures++;
        }
    }
}
