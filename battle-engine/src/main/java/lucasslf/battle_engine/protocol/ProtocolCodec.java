package lucasslf.battle_engine.protocol;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Message codec for the Phase 2 per-turn protocol
 * (docs/phase2-design.md section 3): strict-schema JSON encode/decode
 * for {@code hello} (both directions), {@code ready},
 * {@code shutdown}, {@code turn}, and {@code intent}, on top of
 * {@link StrictJson} and {@link FrameCodec}.
 *
 * <p>Strictness rules, all deliberate (section 3.1/3.4): unknown
 * fields are rejected everywhere (evolution goes through
 * versioning, not tolerance); wrong-typed or non-finite values are
 * rejected; strings are length-capped per field. Decode failures
 * are {@link ProtocolViolationException} — attributable robot
 * faults. Encode failures are {@link IllegalArgumentException} —
 * trusted-side bugs. The one asymmetry is cosmetics: paint/debug
 * excess over the recording-v2 bounds is dropped, not a violation,
 * in both directions, so cosmetics cannot forfeit a robot.
 *
 * <p>Every public entry point here first checks the
 * {@link Phase2Gate} kill-switch ({@code PHASE2_ROBOTS_ENABLED},
 * default off): while off, no Phase 2 path is reachable.
 *
 * <p>Nothing here is wired into the Phase 1 battle path. Slice 2
 * puts this codec on the supervisor side of the per-robot sandbox
 * boundary; until then it is conformance surface with golden-frame
 * and malformed-corpus tests, and carries no trust claim.
 */
public final class ProtocolCodec {

    static final int MAX_NONCE_CHARS = 128;
    static final int MAX_NAME_CHARS = 128;
    static final int MAX_SDK_VERSION_CHARS = 128;
    static final int MAX_EVENTS_PER_TURN = 512;
    static final int MAX_PAINT_OPS_PER_TURN = 100;
    static final int MAX_PAINT_POINTS = 64;
    static final int MAX_PAINT_TEXT_CHARS = 128;
    static final double MAX_PAINT_COORD = 10_000;
    static final int MAX_DEBUG_ENTRIES = 32;
    static final int MAX_DEBUG_CHARS = 128;

    private static final Set<String> COLOR_KEYS =
            Set.of("body", "gun", "radar", "bullet", "scan");

    private ProtocolCodec() {
    }

    // --- dispatch ---------------------------------------------------

    /**
     * The {@code type} field of a frame, for dispatch before full
     * decode. Parses the whole frame strictly (duplicate keys etc.
     * still reject); callers then decode with the matching method.
     */
    public static String peekType(String json)
            throws ProtocolViolationException {
        Phase2Gate.requireEnabled();
        Map<String, Object> map = asObject(StrictJson.parse(json), "frame");
        Object type = map.get("type");
        if (!(type instanceof String s) || s.isEmpty()) {
            throw new ProtocolViolationException(
                    "frame has no string \"type\" field");
        }
        return s;
    }

    // --- hello / ready / shutdown -----------------------------------

    public static String encodeEngineHello(Hello.EngineHello hello) {
        Phase2Gate.requireEnabled();
        List<Object> offered = new ArrayList<>();
        for (ProtocolVersion version : hello.offered()) {
            offered.add(versionMap(version));
        }
        Hello.Config config = hello.config();
        Map<String, Object> configMap = new LinkedHashMap<>();
        configMap.put("battlefieldWidth", config.battlefieldWidth());
        configMap.put("battlefieldHeight", config.battlefieldHeight());
        configMap.put("rounds", config.rounds());
        configMap.put("gunCoolingRate", config.gunCoolingRate());
        configMap.put("robotSize", config.robotSize());
        configMap.put("sentryBorderSize", config.sentryBorderSize());
        configMap.put("hideEnemyNames", config.hideEnemyNames());
        configMap.put("turnBudgetMillis", config.turnBudgetMillis());
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("type", "hello");
        map.put("protocol", offered);
        map.put("displayName", hello.displayName());
        map.put("config", configMap);
        return StrictJson.write(map);
    }

    public static Hello.EngineHello decodeEngineHello(String json)
            throws ProtocolViolationException {
        Phase2Gate.requireEnabled();
        Map<String, Object> map = frameOfType(json, "hello");
        requireOnlyKeys(map, Set.of("type", "protocol", "displayName",
                "config"), "hello");
        List<ProtocolVersion> offered = new ArrayList<>();
        for (Object element : asList(map.get("protocol"), "protocol")) {
            offered.add(decodeVersion(element));
        }
        if (offered.isEmpty() || offered.size() > 16) {
            throw new ProtocolViolationException(
                    "hello protocol offer must have 1..16 versions");
        }
        String displayName = reqString(map, "displayName", MAX_NAME_CHARS);
        Map<String, Object> configMap =
                asObject(map.get("config"), "config");
        requireOnlyKeys(configMap, Set.of("battlefieldWidth",
                "battlefieldHeight", "rounds", "gunCoolingRate",
                "robotSize", "sentryBorderSize", "hideEnemyNames",
                "turnBudgetMillis"), "hello config");
        try {
            Hello.Config config = new Hello.Config(
                    reqInt(configMap, "battlefieldWidth"),
                    reqInt(configMap, "battlefieldHeight"),
                    reqInt(configMap, "rounds"),
                    reqNumber(configMap, "gunCoolingRate"),
                    reqNumber(configMap, "robotSize"),
                    reqInt(configMap, "sentryBorderSize"),
                    reqBool(configMap, "hideEnemyNames"),
                    reqInt(configMap, "turnBudgetMillis"));
            return new Hello.EngineHello(offered, displayName, config);
        } catch (IllegalArgumentException e) {
            throw new ProtocolViolationException(e.getMessage());
        }
    }

    public static String encodeRobotHello(Hello.RobotHello hello) {
        Phase2Gate.requireEnabled();
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("type", "hello");
        map.put("protocol", versionMap(hello.protocol()));
        map.put("sdkVersion", hello.sdkVersion());
        return StrictJson.write(map);
    }

    public static Hello.RobotHello decodeRobotHello(String json)
            throws ProtocolViolationException {
        Phase2Gate.requireEnabled();
        Map<String, Object> map = frameOfType(json, "hello");
        requireOnlyKeys(map, Set.of("type", "protocol", "sdkVersion"),
                "hello");
        return new Hello.RobotHello(decodeVersion(map.get("protocol")),
                reqString(map, "sdkVersion", MAX_SDK_VERSION_CHARS));
    }

    public static String encodeReady() {
        Phase2Gate.requireEnabled();
        return "{\"type\":\"ready\"}";
    }

    public static void decodeReady(String json)
            throws ProtocolViolationException {
        Phase2Gate.requireEnabled();
        requireOnlyKeys(frameOfType(json, "ready"), Set.of("type"),
                "ready");
    }

    public static String encodeShutdown() {
        Phase2Gate.requireEnabled();
        return "{\"type\":\"shutdown\"}";
    }

    public static void decodeShutdown(String json)
            throws ProtocolViolationException {
        Phase2Gate.requireEnabled();
        requireOnlyKeys(frameOfType(json, "shutdown"), Set.of("type"),
                "shutdown");
    }

    private static Map<String, Object> versionMap(ProtocolVersion v) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("major", v.major());
        map.put("minor", v.minor());
        return map;
    }

    private static ProtocolVersion decodeVersion(Object value)
            throws ProtocolViolationException {
        Map<String, Object> map = asObject(value, "protocol version");
        requireOnlyKeys(map, Set.of("major", "minor"),
                "protocol version");
        try {
            return new ProtocolVersion(reqInt(map, "major"),
                    reqInt(map, "minor"));
        } catch (IllegalArgumentException e) {
            throw new ProtocolViolationException(e.getMessage());
        }
    }

    // --- turn ---------------------------------------------------------

    public static String encodeTurn(TurnFrame frame) {
        Phase2Gate.requireEnabled();
        TurnFrame.Status s = frame.status();
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("energy", s.energy());
        status.put("x", s.x());
        status.put("y", s.y());
        status.put("heading", s.heading());
        status.put("gunHeading", s.gunHeading());
        status.put("radarHeading", s.radarHeading());
        status.put("velocity", s.velocity());
        status.put("bodyTurnRemaining", s.bodyTurnRemaining());
        status.put("gunTurnRemaining", s.gunTurnRemaining());
        status.put("radarTurnRemaining", s.radarTurnRemaining());
        status.put("distanceRemaining", s.distanceRemaining());
        status.put("gunHeat", s.gunHeat());
        status.put("others", s.others());
        status.put("numSentries", s.numSentries());
        status.put("roundNum", s.roundNum());
        status.put("numRounds", s.numRounds());

        List<Object> events = new ArrayList<>();
        for (TurnFrame.Event event : frame.events()) {
            String error = eventSchemaError(event.type(), event.fields());
            if (error != null) {
                throw new IllegalArgumentException(error);
            }
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("type", event.type());
            map.put("time", event.time());
            // Canonical field order: schema order, optionals last.
            for (String field : EVENT_FIELDS.get(event.type()).keySet()) {
                if (event.fields().containsKey(field)) {
                    map.put(field, event.fields().get(field));
                }
            }
            events.add(map);
        }

        Map<String, Object> map = new LinkedHashMap<>();
        map.put("type", "turn");
        map.put("seq", frame.seq());
        map.put("nonce", frame.nonce());
        map.put("round", frame.round());
        map.put("turn", frame.turn());
        map.put("status", status);
        map.put("events", events);
        return StrictJson.write(map);
    }

    public static TurnFrame decodeTurn(String json)
            throws ProtocolViolationException {
        Phase2Gate.requireEnabled();
        Map<String, Object> map = frameOfType(json, "turn");
        requireOnlyKeys(map, Set.of("type", "seq", "nonce", "round",
                "turn", "status", "events"), "turn");
        long seq = reqLong(map, "seq");
        String nonce = reqString(map, "nonce", MAX_NONCE_CHARS);
        int round = reqInt(map, "round");
        long turn = reqLong(map, "turn");
        if (seq < 0 || round < 0 || turn < 0 || nonce.isEmpty()) {
            throw new ProtocolViolationException(
                    "turn seq/round/turn must be >= 0, nonce non-empty");
        }
        Map<String, Object> s = asObject(map.get("status"), "status");
        requireOnlyKeys(s, STATUS_KEYS, "status");
        TurnFrame.Status status;
        try {
            status = new TurnFrame.Status(
                    reqNumber(s, "energy"), reqNumber(s, "x"),
                    reqNumber(s, "y"), reqNumber(s, "heading"),
                    reqNumber(s, "gunHeading"),
                    reqNumber(s, "radarHeading"),
                    reqNumber(s, "velocity"),
                    reqNumber(s, "bodyTurnRemaining"),
                    reqNumber(s, "gunTurnRemaining"),
                    reqNumber(s, "radarTurnRemaining"),
                    reqNumber(s, "distanceRemaining"),
                    reqNumber(s, "gunHeat"),
                    reqInt(s, "others"), reqInt(s, "numSentries"),
                    reqInt(s, "roundNum"), reqInt(s, "numRounds"));
        } catch (IllegalArgumentException e) {
            throw new ProtocolViolationException(e.getMessage());
        }
        List<Object> rawEvents = asList(map.get("events"), "events");
        if (rawEvents.size() > MAX_EVENTS_PER_TURN) {
            throw new ProtocolViolationException("too many events: "
                    + rawEvents.size());
        }
        List<TurnFrame.Event> events = new ArrayList<>();
        for (Object raw : rawEvents) {
            Map<String, Object> eventMap = asObject(raw, "event");
            String type = reqString(eventMap, "type", 64);
            long time = reqLong(eventMap, "time");
            Map<String, Object> fields = new LinkedHashMap<>(eventMap);
            fields.remove("type");
            fields.remove("time");
            String error = eventSchemaError(type, fields);
            if (error != null) {
                throw new ProtocolViolationException(error);
            }
            events.add(new TurnFrame.Event(type, time, fields));
        }
        return new TurnFrame(seq, nonce, round, turn, status, events);
    }

    private static final Set<String> STATUS_KEYS = Set.of("energy", "x",
            "y", "heading", "gunHeading", "radarHeading", "velocity",
            "bodyTurnRemaining", "gunTurnRemaining",
            "radarTurnRemaining", "distanceRemaining", "gunHeat",
            "others", "numSentries", "roundNum", "numRounds");

    private enum FieldKind { NUMBER, INTEGER, BOOLEAN, NAME }

    /**
     * Event field schema (section 3.3 table). Insertion order is the
     * canonical encode order; {@link #EVENT_OPTIONAL} names the
     * fields that may be absent (names, when hidden). The status
     * snapshot is the turn frame's {@code status} field, not an
     * event entry. {@code round_ended}/{@code battle_ended} carry no
     * fields in this slice; their results payload is slice 2.
     */
    private static final Map<String, Map<String, FieldKind>> EVENT_FIELDS =
            new LinkedHashMap<>();
    private static final Map<String, Set<String>> EVENT_OPTIONAL =
            new LinkedHashMap<>();

    static {
        eventSchema("scanned", Set.of("name"),
                "name", FieldKind.NAME, "energy", FieldKind.NUMBER,
                "bearing", FieldKind.NUMBER,
                "distance", FieldKind.NUMBER,
                "heading", FieldKind.NUMBER,
                "velocity", FieldKind.NUMBER,
                "sentry", FieldKind.BOOLEAN);
        eventSchema("hit_by_bullet", Set.of("ownerName"),
                "bearing", FieldKind.NUMBER, "power", FieldKind.NUMBER,
                "bulletHeading", FieldKind.NUMBER,
                "bulletVelocity", FieldKind.NUMBER,
                "ownerName", FieldKind.NAME);
        eventSchema("bullet_hit", Set.of("victimName"),
                "victimName", FieldKind.NAME,
                "victimEnergy", FieldKind.NUMBER,
                "bulletId", FieldKind.INTEGER);
        eventSchema("bullet_hit_bullet", Set.of(),
                "bulletId", FieldKind.INTEGER,
                "heading", FieldKind.NUMBER, "power", FieldKind.NUMBER);
        eventSchema("bullet_missed", Set.of(),
                "bulletId", FieldKind.INTEGER);
        eventSchema("hit_robot", Set.of("name"),
                "name", FieldKind.NAME, "bearing", FieldKind.NUMBER,
                "energy", FieldKind.NUMBER,
                "atFault", FieldKind.BOOLEAN);
        eventSchema("hit_wall", Set.of(),
                "bearing", FieldKind.NUMBER);
        eventSchema("robot_death", Set.of("name"),
                "name", FieldKind.NAME);
        eventSchema("death", Set.of());
        eventSchema("win", Set.of());
        eventSchema("round_ended", Set.of());
        eventSchema("battle_ended", Set.of());
        eventSchema("skipped_turn", Set.of(),
                "skippedTurn", FieldKind.INTEGER);
    }

    private static void eventSchema(String type, Set<String> optional,
                                    Object... fieldKinds) {
        Map<String, FieldKind> fields = new LinkedHashMap<>();
        for (int i = 0; i < fieldKinds.length; i += 2) {
            fields.put((String) fieldKinds[i], (FieldKind) fieldKinds[i + 1]);
        }
        EVENT_FIELDS.put(type, fields);
        EVENT_OPTIONAL.put(type, optional);
    }

    /** Schema error message, or {@code null} when the event is valid. */
    private static String eventSchemaError(String type,
                                           Map<String, Object> fields) {
        Map<String, FieldKind> schema = EVENT_FIELDS.get(type);
        if (schema == null) {
            return "unknown event type \"" + type + "\"";
        }
        for (String field : fields.keySet()) {
            if (!schema.containsKey(field)) {
                return "unknown field \"" + field + "\" on event " + type;
            }
        }
        for (Map.Entry<String, FieldKind> entry : schema.entrySet()) {
            Object value = fields.get(entry.getKey());
            if (value == null) {
                if (!EVENT_OPTIONAL.get(type).contains(entry.getKey())) {
                    return "missing field \"" + entry.getKey()
                            + "\" on event " + type;
                }
                continue;
            }
            boolean ok = switch (entry.getValue()) {
                case NUMBER -> value instanceof Number n
                        && Double.isFinite(n.doubleValue());
                case INTEGER -> value instanceof Long
                        || value instanceof Integer;
                case BOOLEAN -> value instanceof Boolean;
                case NAME -> value instanceof String s
                        && s.length() <= MAX_NAME_CHARS;
            };
            if (!ok) {
                return "wrong-typed field \"" + entry.getKey()
                        + "\" on event " + type;
            }
        }
        return null;
    }

    // --- intent -------------------------------------------------------

    private static final Set<String> INTENT_KEYS = Set.of("type", "seq",
            "nonce", "move", "turnBody", "turnGun", "turnRadar", "fire",
            "stop", "resume", "adjustGunForBodyTurn",
            "adjustRadarForGunTurn", "adjustRadarForBodyTurn",
            "maxVelocity", "maxTurnRate", "rescan", "colors", "paint",
            "debug");

    public static String encodeIntent(Intent intent) {
        Phase2Gate.requireEnabled();
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("type", "intent");
        map.put("seq", intent.seq());
        map.put("nonce", intent.nonce());
        putIfPresent(map, "move", intent.move());
        putIfPresent(map, "turnBody", intent.turnBody());
        putIfPresent(map, "turnGun", intent.turnGun());
        putIfPresent(map, "turnRadar", intent.turnRadar());
        if (intent.fire() != null) {
            Map<String, Object> fire = new LinkedHashMap<>();
            fire.put("power", intent.fire().power());
            fire.put("mode", intent.fire().mode().wireName());
            map.put("fire", fire);
        }
        putIfPresent(map, "stop", intent.stop());
        putIfPresent(map, "resume", intent.resume());
        putIfPresent(map, "adjustGunForBodyTurn",
                intent.adjustGunForBodyTurn());
        putIfPresent(map, "adjustRadarForGunTurn",
                intent.adjustRadarForGunTurn());
        putIfPresent(map, "adjustRadarForBodyTurn",
                intent.adjustRadarForBodyTurn());
        putIfPresent(map, "maxVelocity", intent.maxVelocity());
        putIfPresent(map, "maxTurnRate", intent.maxTurnRate());
        putIfPresent(map, "rescan", intent.rescan());
        if (intent.colors() != null) {
            String error = colorsError(intent.colors());
            if (error != null) {
                throw new IllegalArgumentException(error);
            }
            map.put("colors", new LinkedHashMap<>(intent.colors()));
        }
        if (intent.paint() != null) {
            try {
                map.put("paint", normalizePaint(intent.paint()));
            } catch (PaintViolation e) {
                throw new IllegalArgumentException(e.getMessage());
            }
        }
        if (intent.debug() != null) {
            map.put("debug", normalizeDebug(intent.debug()));
        }
        return StrictJson.write(map);
    }

    public static Intent decodeIntent(String json)
            throws ProtocolViolationException {
        Phase2Gate.requireEnabled();
        Map<String, Object> map = frameOfType(json, "intent");
        requireOnlyKeys(map, INTENT_KEYS, "intent");
        long seq = reqLong(map, "seq");
        String nonce = reqString(map, "nonce", MAX_NONCE_CHARS);
        if (seq < 0 || nonce.isEmpty()) {
            throw new ProtocolViolationException(
                    "intent seq must be >= 0, nonce non-empty");
        }
        Intent.Fire fire = null;
        if (map.containsKey("fire")) {
            Map<String, Object> fireMap = asObject(map.get("fire"), "fire");
            requireOnlyKeys(fireMap, Set.of("power", "mode"), "fire");
            fire = new Intent.Fire(reqNumber(fireMap, "power"),
                    Intent.FireMode.fromWireName(
                            reqString(fireMap, "mode", 32)));
        }
        Map<String, String> colors = null;
        if (map.containsKey("colors")) {
            colors = decodeColors(map.get("colors"));
        }
        List<Map<String, Object>> paint = null;
        if (map.containsKey("paint")) {
            List<Object> raw = asList(map.get("paint"), "paint");
            List<Map<String, Object>> ops = new ArrayList<>();
            for (Object element : raw) {
                ops.add(asObject(element, "paint op"));
            }
            try {
                paint = normalizePaint(ops);
            } catch (PaintViolation e) {
                throw new ProtocolViolationException(e.getMessage());
            }
        }
        Map<String, String> debug = null;
        if (map.containsKey("debug")) {
            debug = decodeDebug(map.get("debug"));
        }
        try {
            return new Intent(seq, nonce,
                    optNumber(map, "move"), optNumber(map, "turnBody"),
                    optNumber(map, "turnGun"),
                    optNumber(map, "turnRadar"), fire,
                    optBool(map, "stop"), optBool(map, "resume"),
                    optBool(map, "adjustGunForBodyTurn"),
                    optBool(map, "adjustRadarForGunTurn"),
                    optBool(map, "adjustRadarForBodyTurn"),
                    optNumber(map, "maxVelocity"),
                    optNumber(map, "maxTurnRate"),
                    optBool(map, "rescan"), colors, paint, debug);
        } catch (IllegalArgumentException e) {
            throw new ProtocolViolationException(e.getMessage());
        }
    }

    private static void putIfPresent(Map<String, Object> map,
                                     String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    // --- cosmetics: colors / paint / debug ----------------------------

    private static String colorsError(Map<String, String> colors) {
        for (Map.Entry<String, String> entry : colors.entrySet()) {
            if (!COLOR_KEYS.contains(entry.getKey())) {
                return "unknown color key \"" + entry.getKey() + "\"";
            }
            if (!isHexColor(entry.getValue(), false)) {
                return "invalid color \"" + entry.getValue()
                        + "\" (want #rrggbb)";
            }
        }
        return null;
    }

    private static Map<String, String> decodeColors(Object value)
            throws ProtocolViolationException {
        Map<String, Object> map = asObject(value, "colors");
        Map<String, String> colors = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : map.entrySet()) {
            if (!(entry.getValue() instanceof String s)) {
                throw new ProtocolViolationException(
                        "color values must be strings");
            }
            colors.put(entry.getKey(), s);
        }
        String error = colorsError(colors);
        if (error != null) {
            throw new ProtocolViolationException(error);
        }
        return colors;
    }

    private static boolean isHexColor(String value, boolean allowAlpha) {
        if (value == null || !value.startsWith("#")) {
            return false;
        }
        int digits = value.length() - 1;
        if (digits != 6 && !(allowAlpha && digits == 8)) {
            return false;
        }
        for (int i = 1; i < value.length(); i++) {
            if (Character.digit(value.charAt(i), 16) < 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * Validates and normalizes paint ops to the recording-v2 shape,
     * dropping ops past the per-turn cap without validating them
     * (excess cosmetics are dropped, never a violation). Invalid
     * shapes within the cap are errors, signalled as
     * {@link PaintViolation} for the caller to convert:
     * {@link IllegalArgumentException} when encoding (trusted side),
     * {@link ProtocolViolationException} when decoding.
     */
    private static List<Map<String, Object>> normalizePaint(
            List<Map<String, Object>> ops) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> op : ops) {
            if (out.size() >= MAX_PAINT_OPS_PER_TURN) {
                break;
            }
            String error = paintOpError(op);
            if (error != null) {
                throw new PaintViolation(error);
            }
            out.add(normalizePaintOp(op));
        }
        return out;
    }

    /** Unchecked carrier so decode can convert to a violation. */
    private static final class PaintViolation extends RuntimeException {
        PaintViolation(String message) {
            super(message);
        }
    }

    private static final Map<String, Set<String>> PAINT_REQUIRED =
            Map.of(
                    "line", Set.of("x1", "y1", "x2", "y2"),
                    "rect", Set.of("x", "y", "w", "h"),
                    "oval", Set.of("x", "y", "w", "h"),
                    "arc", Set.of("x", "y", "w", "h", "start", "extent"),
                    "polygon", Set.of("points"),
                    "polyline", Set.of("points"),
                    "text", Set.of("x", "y", "text"));

    private static String paintOpError(Map<String, Object> op) {
        if (!(op.get("op") instanceof String kind)
                || !PAINT_REQUIRED.containsKey(kind)) {
            return "paint op has unknown or missing \"op\"";
        }
        Set<String> allowed = new java.util.HashSet<>(
                PAINT_REQUIRED.get(kind));
        allowed.addAll(Set.of("op", "color", "width", "dash", "clip"));
        if (Set.of("rect", "oval", "arc", "polygon").contains(kind)) {
            allowed.add("fill");
        }
        if (kind.equals("text")) {
            allowed.add("fontSize");
        }
        for (String key : op.keySet()) {
            if (!allowed.contains(key)) {
                return "unknown field \"" + key + "\" on paint op " + kind;
            }
        }
        for (String required : PAINT_REQUIRED.get(kind)) {
            if (!op.containsKey(required)) {
                return "missing field \"" + required
                        + "\" on paint op " + kind;
            }
        }
        for (Map.Entry<String, Object> entry : op.entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();
            String error = switch (key) {
                case "op" -> null;
                case "color" -> value instanceof String s
                        && isHexColor(s, true)
                        ? null : "invalid paint color";
                case "fill" -> value instanceof Boolean
                        ? null : "paint fill must be boolean";
                case "text" -> value instanceof String s
                        && s.length() <= MAX_PAINT_TEXT_CHARS
                        ? null : "paint text must be a string of at most "
                                + MAX_PAINT_TEXT_CHARS + " chars";
                case "points" -> pointsError(value);
                case "dash" -> numberListError(value, 16, true);
                case "clip" -> numberListError(value, 4, false);
                default -> paintNumberError(key, value);
            };
            if (error != null) {
                return error;
            }
        }
        return null;
    }

    private static String paintNumberError(String key, Object value) {
        if (!(value instanceof Number n)
                || !Double.isFinite(n.doubleValue())
                || Math.abs(n.doubleValue()) > MAX_PAINT_COORD) {
            return "paint field \"" + key + "\" must be a finite number"
                    + " within " + MAX_PAINT_COORD;
        }
        if ((key.equals("w") || key.equals("h") || key.equals("width")
                || key.equals("fontSize")) && n.doubleValue() < 0) {
            return "paint field \"" + key + "\" must be >= 0";
        }
        return null;
    }

    private static String pointsError(Object value) {
        if (!(value instanceof List<?> points)
                || points.isEmpty() || points.size() > MAX_PAINT_POINTS) {
            return "paint points must be 1.." + MAX_PAINT_POINTS
                    + " coordinate pairs";
        }
        for (Object point : points) {
            if (!(point instanceof List<?> pair) || pair.size() != 2) {
                return "paint point must be a [x, y] pair";
            }
            for (Object coord : pair) {
                String error = paintNumberError("points", coord);
                if (error != null) {
                    return error;
                }
            }
        }
        return null;
    }

    private static String numberListError(Object value, int maxLength,
                                          boolean nonNegative) {
        if (!(value instanceof List<?> list)
                || list.size() > maxLength
                || (maxLength == 4 && list.size() != 4)) {
            return "paint numeric list has wrong length";
        }
        for (Object element : list) {
            String error = paintNumberError("list", element);
            if (error != null) {
                return error;
            }
            if (nonNegative
                    && ((Number) element).doubleValue() < 0) {
                return "paint dash values must be >= 0";
            }
        }
        return null;
    }

    /** Canonical paint-op field order, so encoding is deterministic
     * regardless of the input map's iteration order. */
    private static final List<String> PAINT_FIELD_ORDER = List.of(
            "x1", "y1", "x2", "y2", "x", "y", "w", "h", "start",
            "extent", "points", "text", "fill", "fontSize", "color",
            "width", "dash", "clip");

    private static Map<String, Object> normalizePaintOp(
            Map<String, Object> op) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("op", op.get("op"));
        for (String key : PAINT_FIELD_ORDER) {
            if (!op.containsKey(key)) {
                continue;
            }
            Object value = op.get(key);
            out.put(key, switch (key) {
                case "points" -> {
                    List<Object> points = new ArrayList<>();
                    for (Object point : (List<?>) value) {
                        List<?> pair = (List<?>) point;
                        points.add(List.of(
                                ((Number) pair.get(0)).doubleValue(),
                                ((Number) pair.get(1)).doubleValue()));
                    }
                    yield points;
                }
                case "dash", "clip" -> {
                    List<Object> numbers = new ArrayList<>();
                    for (Object element : (List<?>) value) {
                        numbers.add(((Number) element).doubleValue());
                    }
                    yield numbers;
                }
                case "color", "fill", "text" -> value;
                default -> ((Number) value).doubleValue();
            });
        }
        return out;
    }

    private static Map<String, String> decodeDebug(Object value)
            throws ProtocolViolationException {
        Map<String, Object> map = asObject(value, "debug");
        Map<String, String> debug = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : map.entrySet()) {
            if (debug.size() >= MAX_DEBUG_ENTRIES) {
                break; // excess dropped, not validated, not a violation
            }
            if (!(entry.getValue() instanceof String s)) {
                throw new ProtocolViolationException(
                        "debug values must be strings");
            }
            debug.put(entry.getKey(), s);
        }
        return normalizeDebug(debug);
    }

    /** Clips keys/values to the recording-v2 bound, drops excess. */
    private static Map<String, String> normalizeDebug(
            Map<String, String> debug) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : debug.entrySet()) {
            if (out.size() >= MAX_DEBUG_ENTRIES) {
                break;
            }
            out.put(clip(entry.getKey()), clip(entry.getValue()));
        }
        return out;
    }

    private static String clip(String s) {
        return s.length() > MAX_DEBUG_CHARS
                ? s.substring(0, MAX_DEBUG_CHARS) : s;
    }

    // --- schema helpers -----------------------------------------------

    private static Map<String, Object> frameOfType(String json,
                                                   String type)
            throws ProtocolViolationException {
        Map<String, Object> map = asObject(StrictJson.parse(json), "frame");
        if (!type.equals(map.get("type"))) {
            throw new ProtocolViolationException(
                    "expected \"" + type + "\" frame, got \""
                            + map.get("type") + "\"");
        }
        return map;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asObject(Object value, String what)
            throws ProtocolViolationException {
        if (!(value instanceof Map)) {
            throw new ProtocolViolationException(what + " must be an object");
        }
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object value, String what)
            throws ProtocolViolationException {
        if (!(value instanceof List)) {
            throw new ProtocolViolationException(what + " must be an array");
        }
        return (List<Object>) value;
    }

    private static void requireOnlyKeys(Map<String, Object> map,
                                        Set<String> allowed, String what)
            throws ProtocolViolationException {
        for (String key : map.keySet()) {
            if (!allowed.contains(key)) {
                throw new ProtocolViolationException(
                        "unknown field \"" + key + "\" in " + what);
            }
        }
    }

    private static String reqString(Map<String, Object> map, String key,
                                    int maxChars)
            throws ProtocolViolationException {
        if (!(map.get(key) instanceof String s)
                || s.length() > maxChars) {
            throw new ProtocolViolationException(
                    "\"" + key + "\" must be a string of at most "
                            + maxChars + " chars");
        }
        return s;
    }

    private static long reqLong(Map<String, Object> map, String key)
            throws ProtocolViolationException {
        if (!(map.get(key) instanceof Long l)) {
            throw new ProtocolViolationException(
                    "\"" + key + "\" must be an integer");
        }
        return l;
    }

    private static int reqInt(Map<String, Object> map, String key)
            throws ProtocolViolationException {
        long value = reqLong(map, key);
        if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
            throw new ProtocolViolationException(
                    "\"" + key + "\" out of int range");
        }
        return (int) value;
    }

    private static double reqNumber(Map<String, Object> map, String key)
            throws ProtocolViolationException {
        if (!(map.get(key) instanceof Number n)
                || !Double.isFinite(n.doubleValue())) {
            throw new ProtocolViolationException(
                    "\"" + key + "\" must be a finite number");
        }
        return n.doubleValue();
    }

    private static boolean reqBool(Map<String, Object> map, String key)
            throws ProtocolViolationException {
        if (!(map.get(key) instanceof Boolean b)) {
            throw new ProtocolViolationException(
                    "\"" + key + "\" must be a boolean");
        }
        return b;
    }

    private static Double optNumber(Map<String, Object> map, String key)
            throws ProtocolViolationException {
        return map.containsKey(key) ? reqNumber(map, key) : null;
    }

    private static Boolean optBool(Map<String, Object> map, String key)
            throws ProtocolViolationException {
        return map.containsKey(key) ? reqBool(map, key) : null;
    }
}
