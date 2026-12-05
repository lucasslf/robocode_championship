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
  - Robot colors in each turn snapshot robot object:
    `"colors":{"body":"#rrggbb","gun":...,"radar":...,"bullet":...,"scan":...}`
    (only colors the robot set).
  - `console` events: one per line written to `robot.out`.
    Bounded: 512 chars/line, 32,768 chars per robot per battle
    counting each line's newline (so empty lines are bounded
    too); a line crossing the budget is clipped to the remainder
    and excess is dropped.
  - `paint` events: drawing captured from `onPaint(Graphics2D)`
    (dispatched once per turn after the status batch) and from
    `getGraphics()` calls in handlers. Ops are JSON objects
    (`line`, `rect`, `oval`, `arc`, `polygon`, `polyline`,
    `text`) in battlefield coordinates (origin bottom-left, y up,
    same as robot positions), with `#rrggbb` color and optional
    stroke width / fill. Bounded: 100 ops per event, 50,000 ops
    per robot per battle, 128 chars of text, 64 polygon points;
    excess is dropped and painting dispatch stops at the cap.
    Shapes other than the listed kinds, images, and glyph vectors
    are not captured.
  - `debug_properties` events: `setDebugProperty` snapshot at
    round end, at most 32 entries, keys/values clipped to 128
    chars.
  - `robot_error` gains `stackTrace` (clipped to 4,096 chars).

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
excess) and exact-duplicate capture events are deduped.
