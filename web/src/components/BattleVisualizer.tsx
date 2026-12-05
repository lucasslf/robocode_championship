"use client";

import { useCallback, useEffect, useMemo, useRef, useState } from "react";

import type {
  BattleReplay,
  ReplayTimelineEvent,
} from "@/lib/api";

const COLORS = ["#1a5276", "#922b21", "#1e8449", "#7d6608", "#6c3483", "#117a65"];
// Old Robocode runs ~30 turns/sec; speed labels are multiples of that.
const TURNS_PER_SECOND = 30;
const SCAN_RANGE = 1200;

function participantLabel(replay: BattleReplay, name: string): string {
  const index = replay.participants.indexOf(name);
  if (replay.config.hideEnemyNames) {
    return `Robot ${index >= 0 ? index + 1 : "?"}`;
  }
  const detail = replay.participantDetails?.find((d) => d.name === name);
  return detail?.displayName ?? name;
}

function eventTurn(event: ReplayTimelineEvent): number {
  return event.turn ?? 0;
}

function eventLabel(
  replay: BattleReplay,
  event: ReplayTimelineEvent,
): string {
  const who = (name?: string | null) =>
    name ? participantLabel(replay, name) : "—";
  switch (event.type) {
    case "shot":
      return `${who(event.robot)} fired (power ${event.power ?? "?"})`;
    case "bullet_hit":
      return `${who(event.shooter)} hit ${who(event.victim)} for ${
        event.damage?.toFixed(1) ?? "?"
      }`;
    case "bullet_hit_bullet":
      return "Bullets collided";
    case "bullet_missed":
      return `${who(event.shooter)} missed`;
    case "robot_hit":
      return "Robots collided";
    case "wall_hit":
      return `${who(event.robot)} hit a wall (${
        event.damage?.toFixed(1) ?? "?"
      })`;
    case "death":
      return `${who(event.robot)} died (${event.cause ?? "unknown"}${
        event.killer ? `, killed by ${who(event.killer)}` : ""
      })`;
    case "skipped_turn":
      return `${who(event.robot)} skipped a turn`;
    case "robot_error":
      return `${who(event.robot)} error: ${event.error ?? ""}`;
    case "round_ended":
      return `Round ended — winner ${who(event.winner)}`;
    case "match_killed":
      return `Match killed (${event.reason ?? "unknown"})`;
    default:
      return event.type;
  }
}

function draw(
  canvas: HTMLCanvasElement,
  replay: BattleReplay,
  frameIndex: number,
) {
  const ctx = canvas.getContext("2d");
  if (!ctx) return;
  const width = replay.config.battlefieldWidth || 800;
  const height = replay.config.battlefieldHeight || 600;
  const scale = canvas.width / width;
  const frame = replay.frames[frameIndex];
  ctx.clearRect(0, 0, canvas.width, canvas.height);
  ctx.fillStyle = "#17202a";
  ctx.fillRect(0, 0, canvas.width, canvas.height);
  ctx.strokeStyle = "rgba(255,255,255,0.08)";
  ctx.lineWidth = 1;
  for (let x = 0; x <= width; x += 100) {
    ctx.beginPath();
    ctx.moveTo(x * scale, 0);
    ctx.lineTo(x * scale, canvas.height);
    ctx.stroke();
  }
  for (let y = 0; y <= height; y += 100) {
    ctx.beginPath();
    ctx.moveTo(0, y * scale);
    ctx.lineTo(canvas.width, y * scale);
    ctx.stroke();
  }
  if (!frame) return;

  const colorFor = (name: string) =>
    COLORS[Math.max(0, replay.participants.indexOf(name)) % COLORS.length];
  const px = (x: number) => x * scale;
  const py = (y: number) => canvas.height - y * scale;
  // Robocode headings: 0 = north, clockwise, in degrees. Canvas
  // angles: 0 = east, clockwise (y down), so subtract 90 degrees.
  const dir = (heading: number) => {
    const rad = (heading * Math.PI) / 180;
    return { dx: Math.sin(rad), dy: -Math.cos(rad) };
  };
  const canvasAngle = (heading: number) =>
    ((heading - 90) * Math.PI) / 180;

  // Scan arcs: the area swept this turn, prevRadarHeading ->
  // radarHeading, out to scan range.
  for (const robot of frame.robots) {
    if (!robot.alive || robot.prevRadarHeading === undefined) continue;
    let sweep = robot.radarHeading - robot.prevRadarHeading;
    while (sweep > 180) sweep -= 360;
    while (sweep < -180) sweep += 360;
    if (Math.abs(sweep) < 0.01) continue;
    ctx.fillStyle = colorFor(robot.name) + "33";
    ctx.beginPath();
    ctx.moveTo(px(robot.x), py(robot.y));
    ctx.arc(
      px(robot.x),
      py(robot.y),
      SCAN_RANGE * scale,
      canvasAngle(robot.prevRadarHeading),
      canvasAngle(robot.radarHeading),
      sweep < 0,
    );
    ctx.closePath();
    ctx.fill();
  }

  // Bullet trails (prev -> current segment) and bullets.
  for (const bullet of frame.bullets) {
    ctx.strokeStyle = colorFor(bullet.owner);
    ctx.lineWidth = Math.max(1, bullet.power * scale);
    ctx.beginPath();
    ctx.moveTo(px(bullet.prevX ?? bullet.x), py(bullet.prevY ?? bullet.y));
    ctx.lineTo(px(bullet.x), py(bullet.y));
    ctx.stroke();
    ctx.fillStyle = colorFor(bullet.owner);
    ctx.beginPath();
    ctx.arc(
      px(bullet.x),
      py(bullet.y),
      Math.max(2, bullet.power * 1.6 * scale),
      0,
      Math.PI * 2,
    );
    ctx.fill();
  }
  ctx.lineWidth = 1;

  // Bullet explosions: expanding, fading rings.
  const explosionTurns = replay.config.bulletExplosionTurns || 17;
  for (const explosion of frame.explosions ?? []) {
    const progress =
      1 - Math.max(0, explosion.explosionTurnsLeft) / explosionTurns;
    ctx.strokeStyle = `rgba(243, 156, 18, ${0.9 * (1 - progress)})`;
    ctx.lineWidth = 2 * scale;
    ctx.beginPath();
    ctx.arc(
      px(explosion.x),
      py(explosion.y),
      (6 + progress * 30) * scale,
      0,
      Math.PI * 2,
    );
    ctx.stroke();
  }
  ctx.lineWidth = 1;

  const robotSize = (replay.config.robotSize || 36) * scale;
  for (const robot of frame.robots) {
    const color = colorFor(robot.name);
    const x = px(robot.x);
    const y = py(robot.y);
    ctx.save();
    ctx.globalAlpha = robot.alive ? 1 : 0.3;
    if (robot.alive) {
      // Radar line.
      const radar = dir(robot.radarHeading);
      ctx.strokeStyle = "rgba(255,255,255,0.35)";
      ctx.beginPath();
      ctx.moveTo(x, y);
      ctx.lineTo(x + radar.dx * robotSize * 1.6, y + radar.dy * robotSize * 1.6);
      ctx.stroke();
    }
    // Body.
    const body = dir(robot.heading);
    ctx.translate(x, y);
    ctx.rotate(Math.atan2(body.dy, body.dx));
    ctx.fillStyle = color;
    ctx.fillRect(-robotSize / 2, -robotSize / 2, robotSize, robotSize);
    ctx.strokeStyle = "#fff";
    ctx.strokeRect(-robotSize / 2, -robotSize / 2, robotSize, robotSize);
    ctx.restore();
    if (robot.alive) {
      // Gun.
      const gun = dir(robot.gunHeading);
      ctx.strokeStyle = "#fff";
      ctx.lineWidth = 3 * scale;
      ctx.beginPath();
      ctx.moveTo(x, y);
      ctx.lineTo(x + gun.dx * robotSize * 0.9, y + gun.dy * robotSize * 0.9);
      ctx.stroke();
      ctx.lineWidth = 1;
    }
    // Name (with version) + energy, clamped inside the canvas.
    const label = `${participantLabel(replay, robot.name)} · ${Math.max(
      0,
      robot.energy,
    ).toFixed(0)}`;
    ctx.fillStyle = "#fff";
    ctx.font = `${12 * scale}px system-ui, sans-serif`;
    ctx.textAlign = "center";
    const halfLabel = ctx.measureText(label).width / 2;
    const labelX = Math.min(
      Math.max(x, halfLabel + 2),
      canvas.width - halfLabel - 2,
    );
    const labelY = Math.max(
      12 * scale,
      y - robotSize / 2 - 6 * scale,
    );
    ctx.fillText(label, labelX, labelY);
  }
}

export function BattleVisualizer({ replay }: { replay: BattleReplay }) {
  const canvasRef = useRef<HTMLCanvasElement>(null);
  const [frame, setFrame] = useState(0);
  const [playing, setPlaying] = useState(true);
  const [speed, setSpeed] = useState(1);
  const [turnInput, setTurnInput] = useState("");
  const [eventFilter, setEventFilter] = useState("all");
  const width = replay.config.battlefieldWidth || 800;
  const height = replay.config.battlefieldHeight || 600;
  const events = useMemo(
    () => replay.timelineEvents ?? [],
    [replay.timelineEvents],
  );
  const lastTurn = replay.frames[replay.frames.length - 1]?.turn ?? 0;

  const seekTurn = useCallback(
    (turn: number) => {
      if (replay.frames.length === 0) return;
      let best = 0;
      for (let i = 0; i < replay.frames.length; i++) {
        if (replay.frames[i].turn <= turn) best = i;
        else break;
      }
      // Prefer the first frame at/after the event when it is closer.
      const next = replay.frames[best + 1];
      if (
        next &&
        Math.abs(next.turn - turn) < Math.abs(replay.frames[best].turn - turn)
      ) {
        best += 1;
      }
      setPlaying(false);
      setFrame(best);
    },
    [replay.frames],
  );

  const step = useCallback(
    (delta: number) => {
      setPlaying(false);
      setFrame((current) =>
        Math.min(
          Math.max(0, current + delta),
          Math.max(0, replay.frames.length - 1),
        ),
      );
    },
    [replay.frames.length],
  );

  useEffect(() => {
    if (canvasRef.current) draw(canvasRef.current, replay, frame);
  }, [replay, frame]);

  useEffect(() => {
    if (!playing || replay.frames.length < 2) return;
    // Each frame spans `stride` turns, so the interval scales with
    // stride: 1x is TURNS_PER_SECOND turns per second.
    const timer = window.setInterval(
      () => {
        setFrame((current) => {
          if (current >= replay.frames.length - 1) {
            setPlaying(false);
            return current;
          }
          return current + 1;
        });
      },
      (replay.stride * 1000) / (TURNS_PER_SECOND * speed),
    );
    return () => window.clearInterval(timer);
  }, [playing, speed, replay.frames.length, replay.stride]);

  useEffect(() => {
    const onKey = (event: KeyboardEvent) => {
      const target = event.target as HTMLElement | null;
      if (
        target &&
        ["INPUT", "SELECT", "TEXTAREA"].includes(target.tagName)
      ) {
        return;
      }
      if (event.key === " ") {
        event.preventDefault();
        setPlaying((value) => !value);
      } else if (event.key === "ArrowRight") {
        step(1);
      } else if (event.key === "ArrowLeft") {
        step(-1);
      } else if (event.key === "Home") {
        setPlaying(false);
        setFrame(0);
      } else if (event.key === "End") {
        setPlaying(false);
        setFrame(Math.max(0, replay.frames.length - 1));
      }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [step, replay.frames.length]);

  const current = replay.frames[frame];
  const filteredEvents =
    eventFilter === "all"
      ? events
      : events.filter((event) => event.type === eventFilter);
  const eventTypes = [...new Set(events.map((event) => event.type))];
  const deaths = events.filter((event) => event.type === "death");
  const deathCause = (name: string) =>
    events.find(
      (event) =>
        event.type === "death" &&
        event.robot === name &&
        eventTurn(event) <= (current?.turn ?? 0),
    )?.cause;

  return (
    <div className="stack">
      <canvas
        ref={canvasRef}
        width={width * 2}
        height={height * 2}
        className="battle-canvas"
        aria-label={`Battle replay, round ${replay.round}`}
      />
      <div className="row">
        <button
          type="button"
          className="button secondary"
          onClick={() => {
            if (frame >= replay.frames.length - 1) setFrame(0);
            setPlaying(!playing);
          }}
        >
          {playing ? "Pause" : "Play"}
        </button>
        <button
          type="button"
          className="button secondary"
          onClick={() => step(-1)}
          aria-label="Previous frame"
        >
          ← Step
        </button>
        <button
          type="button"
          className="button secondary"
          onClick={() => step(1)}
          aria-label="Next frame"
        >
          Step →
        </button>
        <span className="muted">
          Round {replay.round}/{replay.rounds}
          {current ? ` · turn ${current.turn}/${lastTurn}` : ""}
        </span>
        <label>
          Speed{" "}
          <select
            value={speed}
            onChange={(event) => setSpeed(Number(event.target.value))}
          >
            <option value={0.5}>0.5× (15 turns/s)</option>
            <option value={1}>1× (30 turns/s)</option>
            <option value={2}>2× (60 turns/s)</option>
            <option value={4}>4× (120 turns/s)</option>
          </select>
        </label>
        <label>
          Go to turn{" "}
          <input
            type="number"
            min={0}
            max={lastTurn}
            value={turnInput}
            onChange={(event) => setTurnInput(event.target.value)}
            onKeyDown={(event) => {
              if (event.key === "Enter") {
                seekTurn(Number(turnInput) || 0);
              }
            }}
            style={{ width: "6em" }}
          />
        </label>
        <button
          type="button"
          className="button secondary"
          onClick={() => seekTurn(Number(turnInput) || 0)}
        >
          Jump
        </button>
        {deaths.map((death, index) => (
          <button
            key={`${eventTurn(death)}-${death.robot}-${index}`}
            type="button"
            className="button secondary"
            onClick={() => seekTurn(eventTurn(death))}
          >
            ☠ {participantLabel(replay, death.robot ?? "")} @
            {eventTurn(death)}
          </button>
        ))}
      </div>
      <input
        type="range"
        min={0}
        max={Math.max(0, replay.frames.length - 1)}
        value={frame}
        onChange={(event) => {
          setPlaying(false);
          setFrame(Number(event.target.value));
        }}
        aria-label="Replay position"
      />
      {events.length > 0 && lastTurn > 0 ? (
        <div
          aria-label="Event markers"
          style={{ position: "relative", height: "1.2em" }}
        >
          {events
            .filter((event) =>
              ["death", "robot_error", "skipped_turn", "round_ended"].includes(
                event.type,
              ),
            )
            .map((event, index) => (
              <button
                key={`${event.type}-${eventTurn(event)}-${index}`}
                type="button"
                title={`Turn ${eventTurn(event)}: ${eventLabel(replay, event)}`}
                aria-label={`Seek to turn ${eventTurn(event)}: ${eventLabel(replay, event)}`}
                onClick={() => seekTurn(eventTurn(event))}
                style={{
                  position: "absolute",
                  left: `${(eventTurn(event) / lastTurn) * 100}%`,
                  transform: "translateX(-50%)",
                  background: "none",
                  border: "none",
                  cursor: "pointer",
                  padding: 0,
                  color:
                    event.type === "death"
                      ? "#e74c3c"
                      : event.type === "robot_error"
                        ? "#f39c12"
                        : "inherit",
                }}
              >
                {event.type === "death"
                  ? "☠"
                  : event.type === "robot_error"
                    ? "⚠"
                    : event.type === "skipped_turn"
                      ? "⏭"
                      : "🏁"}
              </button>
            ))}
        </div>
      ) : null}
      {current ? (
        <table>
          <thead>
            <tr>
              <th>Robot</th>
              <th>Energy</th>
              <th>Gun heat</th>
              <th>Battle score</th>
              <th>Velocity</th>
              <th>Position</th>
              <th>Headings (body/gun/radar)</th>
            </tr>
          </thead>
          <tbody>
            {current.robots.map((robot) => (
              <tr key={robot.name}>
                <td>
                  {participantLabel(replay, robot.name)}
                  {robot.alive
                    ? ""
                    : ` (dead${deathCause(robot.name) ? `: ${deathCause(robot.name)}` : ""})`}
                </td>
                <td>{Math.max(0, robot.energy).toFixed(1)}</td>
                <td>
                  {robot.gunHeat.toFixed(2)}
                  {robot.gunHeat > 0 ? " 🔥" : ""}
                </td>
                <td>{robot.score.toFixed(0)}</td>
                <td>{robot.velocity.toFixed(1)}</td>
                <td>
                  {robot.x.toFixed(0)}, {robot.y.toFixed(0)}
                </td>
                <td>
                  {robot.heading.toFixed(0)}° / {robot.gunHeading.toFixed(0)}
                  ° / {robot.radarHeading.toFixed(0)}°
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      ) : (
        <p className="muted">No frames recorded for this round.</p>
      )}
      {events.length > 0 ? (
        <div className="stack">
          <label>
            Events{" "}
            <select
              value={eventFilter}
              onChange={(event) => setEventFilter(event.target.value)}
            >
              <option value="all">All ({events.length})</option>
              {eventTypes.map((type) => (
                <option key={type} value={type}>
                  {type} ({events.filter((e) => e.type === type).length})
                </option>
              ))}
            </select>
          </label>
          <div style={{ maxHeight: "12em", overflowY: "auto" }}>
            {filteredEvents.map((event, index) => (
              <div key={`${event.type}-${eventTurn(event)}-${index}`}>
                <button
                  type="button"
                  className="button secondary"
                  onClick={() => seekTurn(eventTurn(event))}
                >
                  Turn {eventTurn(event)}
                </button>{" "}
                {eventLabel(replay, event)}
              </div>
            ))}
          </div>
        </div>
      ) : null}
    </div>
  );
}
