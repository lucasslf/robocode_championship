# Recording schema

Recordings are gzipped JSON Lines, one event per line. Every event
carries `type` and `battleId`; round-scoped events also carry
`round` and `turn`.

## Versions

- **v1** (implicit, no `schemaVersion` field): battle/round/turn
  snapshots, shots, hits, scans, deaths, skipped turns,
  `robot_error` (message only), results.
- **v2** (`"schemaVersion":2` on `battle_started`): everything in
  v1, plus capture-time data that cannot be reconstructed later:
  - `participantDetails` entries carry `identity` (the unique
    participant name, suffixed `#2` for duplicates), `name`,
    `version`, and `displayName`, in participant order.
  - Robot colors in each turn snapshot robot object:
    `"colors":{"body":"#rrggbb","gun":...,"radar":...,"bullet":...,"scan":...}`
    (only colors the robot set; translucent colors are
    `#rrggbbaa`). Colors reset each round with the fresh robot
    instance. Bullets carry their fire-time `color` when set, so
    changing bullet color does not recolor bullets in flight.
  - `console` events: one per line written to `robot.out`.
    Bounded: 512 chars/line, 32,768 chars per robot per battle
    counting each line's newline (so empty lines are bounded
    too); a line crossing the budget is clipped to the remainder
    with an in-band `...[console truncated]` marker and excess is
    dropped. A `flush()` mid-line does not split the line, and
    multi-byte UTF-8 split across writes decodes correctly.
    Constructor/static-init `System.out` output is discarded by
    the output guard (it would precede `battle_started`).
  - `paint` events: drawing captured from `onPaint(Graphics2D)`
    (dispatched once per turn after the status batch, never
    before `run()` starts) and from `getGraphics()` calls in
    handlers. Paint is per-turn: the replay shows exactly the
    frame's paint, merged across dispatch batches. `onPaint` CPU
    is not charged to the per-turn budget, and gameplay API calls
    from `onPaint` (fire/move/turn/execute/…) are no-ops.
    Ops are JSON objects
    (`line`, `rect`, `oval`, `arc`, `polygon`, `polyline`,
    `text`) in battlefield coordinates (origin bottom-left, y up,
    same as robot positions), with `#rrggbb[aa]` color (color
    alpha × `AlphaComposite` alpha) and optional stroke width
    (transform-scaled), dash pattern, clip bounding box, fill,
    and text `fontSize`. Rotated/sheared rects/ovals/arcs and
    general shapes (`Path2D`, `RoundRectangle2D`, `Area`, …) are
    flattened to sampled polygons/polylines; polygons over 64
    points are evenly sampled, not truncated. Bounded: 100 ops
    per event, 50,000 ops per robot per battle, 128 chars of
    text, 64 polygon points; excess is dropped, painting dispatch
    stops at the cap, and the paint event is flagged
    `"truncated":true`. Images, glyph vectors, gradients/`Paint`
    other than a plain `Color`, and XOR mode are not captured.
  - `debug_properties` events: `setDebugProperty` snapshot taken
    after round-end handler dispatch (so values set in
    `onRoundEnded`/`onWin`/`onDeath` are included), at most 32
    entries, keys/values clipped to 128 chars, flagged
    `"truncated":true` when entries are dropped or clipped. A
    null key is ignored; a null value removes the key.
  - `robot_error` gains `stackTrace` (clipped to 4,096 chars).
  - Capture events after `battle_ended` (zombie robot threads)
    are dropped, never recorded.

## Decision (issue #93)

Painting is captured, not deferred: capture-time losses are
permanent, and the bounded op format above keeps recordings
validator-checkable. The validator accepts schema versions 1–2,
rejects newer versions, rejects v2-only events in v1 recordings,
and enforces every bound above. Future extensions bump
`schemaVersion` and extend the validator whitelist in the same
change.

## Capture access (issue #153)

Console, paint, debug properties, and `robot_error`
error/stackTrace are the robot owner's data — they expose the
bot's internal model — so the replay endpoint serves them only
for participants the web tier asserts the viewer owns (admins
get both). Non-owners still see the public replay and timeline
markers, with error details stripped. The replay capture payload
is additionally capped per round (`captureTruncated` flags
excess) and exact-duplicate capture events are deduped. The
timeline payload is capped the same way, with deaths, errors,
and the round end prioritized over routine events
(`timelineTruncated` flags excess), and `round_ended` is
normalized to carry `turn` alongside `turns`.
