"use client";

import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useRouter } from "next/navigation";
import { ResponsiveTable } from "./ResponsiveTable";

import type {
  BattleReplay,
  ReplayCaptureEvent,
  ReplayTimelineEvent,
} from "@/lib/api";
import {
  humanizeEventType,
  paintEventsForFrame,
  timelineEventTurn,
} from "@/lib/replay-utils";

// Bright on the dark arena; the old navy/maroon/olive set was
// near-invisible against #17202a.
const COLORS = ["#4da3ff", "#ff6b5e", "#3ddc84", "#ffc94d", "#c792ea", "#2dd4bf"];
// Old Robocode runs ~30 turns/sec; speed labels are multiples of that.
const TURNS_PER_SECOND = 30;
const SCAN_RANGE = 1200;
// Bound DOM nodes / tab stops in the event list (issue #161, UX 9);
// "Show more" reveals the rest in chunks.
const EVENT_PAGE = 100;
const CONSOLE_TAIL_LINES = 500;

function participantLabel(replay: BattleReplay, name: string): string {
  const index = replay.participants.indexOf(name);
  if (replay.config.hideEnemyNames) {
    return `Robot ${index >= 0 ? index + 1 : "?"}`;
  }
  // Details are in participant order; look up by index/identity so
  // duplicate robot names get their own version label (F10).
  const byIndex = index >= 0 ? replay.participantDetails?.[index] : undefined;
  const detail =
    byIndex && (byIndex.identity === name || byIndex.name === name)
      ? byIndex
      : replay.participantDetails?.find(
          (d) => d.identity === name || d.name === name,
        );
  return detail?.displayName ?? name;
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
      return `Bullets collided (${who(event.robotA as string)} / ${who(
        event.robotB as string,
      )})`;
    case "bullet_missed":
      return `${who(event.shooter)} missed`;
    case "robot_hit":
      return `${who(event.robotA as string)} and ${who(
        event.robotB as string,
      )} collided`;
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
      return `${who(event.robot)} error${event.error ? `: ${event.error}` : ""}`;
    case "round_ended":
      return event.winner
        ? `Round ended — winner ${who(event.winner)}`
        : "Round ended — drawn, no winner";
    case "match_killed":
      return `Match killed (${event.reason ?? "unknown"})`;
    default:
      return humanizeEventType(event.type);
  }
}

function draw(
  canvas: HTMLCanvasElement,
  replay: BattleReplay,
  frameIndex: number,
  paintEvents: ReplayCaptureEvent[],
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
  ctx.strokeStyle = "rgba(255,255,255,0.1)";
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

  // Per-turn paint only (F4): the caller selected exactly this
  // frame's paint events, merged across dispatch batches.
  for (const event of paintEvents) {
    for (const op of event.ops ?? []) {
      ctx.save();
      if (op.clip) {
        const [cx, cy, cw, ch] = op.clip;
        ctx.beginPath();
        ctx.rect(px(cx), py(cy + ch), cw * scale, ch * scale);
        ctx.clip();
      }
      ctx.strokeStyle = op.color ?? colorFor(event.robot);
      ctx.fillStyle = op.color ?? colorFor(event.robot);
      ctx.lineWidth = Math.max(1, (op.width ?? 1) * scale);
      ctx.setLineDash((op.dash ?? []).map((d) => d * scale));
      ctx.beginPath();
      if (op.op === "line") {
        ctx.moveTo(px(op.x1 ?? 0), py(op.y1 ?? 0));
        ctx.lineTo(px(op.x2 ?? 0), py(op.y2 ?? 0));
        ctx.stroke();
      } else if (op.op === "rect") {
        const x = px(op.x ?? 0); const y = py((op.y ?? 0) + (op.h ?? 0));
        const w = (op.w ?? 0) * scale; const h = (op.h ?? 0) * scale;
        if (op.fill) ctx.fillRect(x, y, w, h); else ctx.strokeRect(x, y, w, h);
      } else if (op.op === "oval" || op.op === "arc") {
        const cx = px((op.x ?? 0) + (op.w ?? 0) / 2);
        const cy = py((op.y ?? 0) + (op.h ?? 0) / 2);
        if (op.op === "arc") {
          // Java angles are CCW in y-up coords; canvas is y-down,
          // so negate, and a positive extent sweeps anticlockwise
          // on canvas. Negative extents sweep the other way (the
          // old math drew the complement). Filled arcs are pies.
          const start = -((op.start ?? 0) * Math.PI) / 180;
          const end = -(((op.start ?? 0) + (op.extent ?? 0)) * Math.PI) / 180;
          if (op.fill) ctx.moveTo(cx, cy);
          ctx.ellipse(
            cx, cy,
            Math.abs((op.w ?? 0) * scale) / 2,
            Math.abs((op.h ?? 0) * scale) / 2, 0,
            start, end, (op.extent ?? 0) > 0,
          );
          if (op.fill) ctx.closePath();
        } else {
          ctx.ellipse(
            cx, cy,
            Math.abs((op.w ?? 0) * scale) / 2,
            Math.abs((op.h ?? 0) * scale) / 2, 0, 0, Math.PI * 2,
          );
        }
        if (op.fill) ctx.fill(); else ctx.stroke();
      } else if (op.op === "polygon" || op.op === "polyline") {
        (op.points ?? []).forEach(([x, y], i) => {
          if (i === 0) ctx.moveTo(px(x), py(y)); else ctx.lineTo(px(x), py(y));
        });
        if (op.op === "polygon") ctx.closePath();
        if (op.fill) ctx.fill(); else ctx.stroke();
      } else if (op.op === "text" && op.text) {
        const fontPx = Math.max(8, (op.fontSize ?? 12) * scale);
        ctx.font = `${fontPx}px system-ui, sans-serif`;
        ctx.textAlign = "left";
        ctx.fillText(op.text, px(op.x ?? 0), py(op.y ?? 0));
      }
      ctx.restore();
    }
  }
  ctx.lineWidth = 1;
  ctx.setLineDash([]);

  // Scan arcs: the area swept this turn, prevRadarHeading ->
  // radarHeading, out to scan range.
  for (const robot of frame.robots) {
    if (!robot.alive || robot.prevRadarHeading === undefined) continue;
    let sweep = robot.radarHeading - robot.prevRadarHeading;
    while (sweep > 180) sweep -= 360;
    while (sweep < -180) sweep += 360;
    if (Math.abs(sweep) < 0.01) continue;
    ctx.save();
    ctx.globalAlpha = 0.2;
    ctx.fillStyle = robot.colors?.scan ?? colorFor(robot.name);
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
    ctx.restore();
  }

  const bulletColor = (bullet: (typeof frame.bullets)[number]) =>
    bullet.color ??
    frame.robots.find((r) => r.name === bullet.owner)?.colors?.bullet ??
    colorFor(bullet.owner);

  // Bullet trails (prev -> current segment) and bullets.
  for (const bullet of frame.bullets) {
    ctx.strokeStyle = bulletColor(bullet);
    ctx.lineWidth = Math.max(1, bullet.power * scale);
    ctx.beginPath();
    ctx.moveTo(px(bullet.prevX ?? bullet.x), py(bullet.prevY ?? bullet.y));
    ctx.lineTo(px(bullet.x), py(bullet.y));
    ctx.stroke();
    ctx.fillStyle = bulletColor(bullet);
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
    const color = robot.colors?.body ?? colorFor(robot.name);
    const x = px(robot.x);
    const y = py(robot.y);
    ctx.save();
    ctx.globalAlpha = robot.alive ? 1 : 0.3;
    if (robot.alive) {
      // Radar sweep line.
      const radar = dir(robot.radarHeading);
      ctx.strokeStyle = robot.colors?.radar ?? robot.colors?.scan
        ?? "rgba(255,255,255,0.35)";
      ctx.beginPath();
      ctx.moveTo(x, y);
      ctx.lineTo(x + radar.dx * robotSize * 1.6, y + radar.dy * robotSize * 1.6);
      ctx.stroke();
    }
    // Body, with a heading notch so body direction is visible even
    // when gun/radar point elsewhere.
    const body = dir(robot.heading);
    ctx.translate(x, y);
    ctx.rotate(Math.atan2(body.dy, body.dx));
    ctx.fillStyle = color;
    ctx.fillRect(-robotSize / 2, -robotSize / 2, robotSize, robotSize);
    ctx.strokeStyle = "#fff";
    ctx.strokeRect(-robotSize / 2, -robotSize / 2, robotSize, robotSize);
    ctx.fillStyle = "#fff";
    ctx.beginPath();
    ctx.moveTo(robotSize / 2, 0);
    ctx.lineTo(robotSize / 4, -robotSize / 5);
    ctx.lineTo(robotSize / 4, robotSize / 5);
    ctx.closePath();
    ctx.fill();
    if (!robot.alive) {
      // Debris cross over the wreck.
      ctx.strokeStyle = "#e74c3c";
      ctx.lineWidth = Math.max(1, 2 * scale);
      ctx.beginPath();
      ctx.moveTo(-robotSize / 2, -robotSize / 2);
      ctx.lineTo(robotSize / 2, robotSize / 2);
      ctx.moveTo(robotSize / 2, -robotSize / 2);
      ctx.lineTo(-robotSize / 2, robotSize / 2);
      ctx.stroke();
    }
    ctx.restore();
    if (robot.alive) {
      // Gun.
      const gun = dir(robot.gunHeading);
      ctx.strokeStyle = robot.colors?.gun ?? "#fff";
      ctx.lineWidth = 3 * scale;
      ctx.beginPath();
      ctx.moveTo(x, y);
      ctx.lineTo(x + gun.dx * robotSize * 0.9, y + gun.dy * robotSize * 0.9);
      ctx.stroke();
      ctx.lineWidth = 1;
      // Energy bar under the robot (100 = full).
      const barW = robotSize;
      const barH = Math.max(2, 3 * scale);
      const barX = x - barW / 2;
      const barY = y + robotSize / 2 + 3 * scale;
      ctx.fillStyle = "rgba(255,255,255,0.25)";
      ctx.fillRect(barX, barY, barW, barH);
      ctx.fillStyle = robot.energy > 30 ? "#2ecc71" : "#e74c3c";
      ctx.fillRect(
        barX, barY,
        barW * Math.min(1, Math.max(0, robot.energy / 100)), barH,
      );
    }
    // Name (with version) + energy, clamped inside the canvas.
    const label = `${participantLabel(replay, robot.name)} · ${Math.max(
      0,
      robot.energy,
    ).toFixed(0)}`;
    ctx.fillStyle = "#fff";
    ctx.strokeStyle = "rgba(0,0,0,0.75)";
    ctx.lineWidth = 3;
    ctx.lineJoin = "round";
    const displayScale = canvas.clientWidth
      ? canvas.clientWidth / canvas.width
      : 1;
    const labelPx = Math.min(56, Math.max(12, Math.round(12 / displayScale)));
    ctx.font = `${labelPx}px system-ui, sans-serif`;
    ctx.textAlign = "center";
    const halfLabel = ctx.measureText(label).width / 2;
    const labelX = Math.min(
      Math.max(x, halfLabel + 2),
      canvas.width - halfLabel - 2,
    );
    const labelY = Math.max(
      labelPx,
      y - robotSize / 2 - 6 * scale,
    );
    ctx.strokeText(label, labelX, labelY);
    ctx.fillText(label, labelX, labelY);
  }
}

export function BattleVisualizer({
  replay,
  battleId,
  initialSpeed = 1,
  initialPlaying = null,
}: {
  replay: BattleReplay;
  battleId?: string;
  initialSpeed?: number;
  /** Null = autoplay unless the user prefers reduced motion. */
  initialPlaying?: boolean | null;
}) {
  const router = useRouter();
  const canvasRef = useRef<HTMLCanvasElement>(null);
  const [frame, setFrame] = useState(0);
  // Start paused; the effect below autoplays only when allowed, so
  // reduced-motion users never see motion start.
  const [playing, setPlaying] = useState(false);
  const [speed, setSpeed] = useState(initialSpeed);
  const [turnInput, setTurnInput] = useState("");
  const [eventFilter, setEventFilter] = useState("all");
  const [visibleEvents, setVisibleEvents] = useState(EVENT_PAGE);
  const [hiddenPaint, setHiddenPaint] = useState<string[]>([]);
  const [canvasVersion, setCanvasVersion] = useState(0);
  const width = replay.config.battlefieldWidth || 800;
  const height = replay.config.battlefieldHeight || 600;
  const events = useMemo(
    () => replay.timelineEvents ?? [],
    [replay.timelineEvents],
  );
  const lastTurn = replay.frames[replay.frames.length - 1]?.turn ?? 0;
  const current = replay.frames[frame];

  // Precomputed indexes so a playback tick is O(frame), not
  // O(all events) (F5).
  const eventCounts = useMemo(() => {
    const counts = new Map<string, number>();
    for (const event of events) {
      counts.set(event.type, (counts.get(event.type) ?? 0) + 1);
    }
    return counts;
  }, [events]);
  const deaths = useMemo(
    () => events.filter((event) => event.type === "death"),
    [events],
  );
  const deathCauseByRobot = useMemo(() => {
    const map = new Map<string, { turn: number; cause?: string }>();
    for (const death of deaths) {
      if (death.robot && !map.has(death.robot)) {
        map.set(death.robot, {
          turn: timelineEventTurn(death),
          cause: death.cause,
        });
      }
    }
    return map;
  }, [deaths]);
  const roundEnded = useMemo(
    () => events.find((event) => event.type === "round_ended"),
    [events],
  );
  const filteredEvents = useMemo(
    () =>
      eventFilter === "all"
        ? events
        : events.filter((event) => event.type === eventFilter),
    [events, eventFilter],
  );
  // Markers: deaths/errors/round-end individually; skipped turns
  // aggregated per robot so spam cannot flood the strip (F5/UX 9).
  const markers = useMemo(() => {
    const out: {
      key: string;
      turn: number;
      glyph: string;
      color: string;
      label: string;
    }[] = [];
    const skipped = new Map<string, { count: number; firstTurn: number }>();
    for (const event of events) {
      const turn = timelineEventTurn(event);
      if (event.type === "skipped_turn") {
        const robot = event.robot ?? "?";
        const entry = skipped.get(robot) ?? { count: 0, firstTurn: turn };
        entry.count++;
        skipped.set(robot, entry);
      } else if (
        event.type === "death" ||
        event.type === "robot_error" ||
        event.type === "round_ended" ||
        event.type === "match_killed"
      ) {
        out.push({
          key: `${event.type}-${turn}-${out.length}`,
          turn,
          glyph:
            event.type === "death"
              ? "☠"
              : event.type === "robot_error"
                ? "⚠"
                : "🏁",
          color:
            event.type === "death"
              ? "#e74c3c"
              : event.type === "robot_error"
                ? "#f39c12"
                : "inherit",
          label: `Turn ${turn}: ${eventLabel(replay, event)}`,
        });
      }
    }
    for (const [robot, entry] of skipped) {
      out.push({
        key: `skipped-${robot}`,
        turn: entry.firstTurn,
        glyph: "⏭",
        color: "inherit",
        label: `${participantLabel(replay, robot)} skipped ${entry.count} turn${
          entry.count === 1 ? "" : "s"
        } (first at turn ${entry.firstTurn})`,
      });
    }
    return out;
  }, [events, replay]);

  const paintRobots = useMemo(
    () => [
      ...new Set(
        (replay.events ?? [])
          .filter((e) => e.type === "paint")
          .map((e) => e.robot),
      ),
    ],
    [replay.events],
  );
  const paintTruncated = useMemo(
    () =>
      (replay.events ?? []).some(
        (e) => e.type === "paint" && e.truncated,
      ),
    [replay.events],
  );
  const hiddenPaintSet = useMemo(() => new Set(hiddenPaint), [hiddenPaint]);
  const framePaint = useMemo(
    () =>
      current
        ? paintEventsForFrame(replay.events, current.turn, hiddenPaintSet)
        : [],
    [replay.events, current, hiddenPaintSet],
  );
  // Console/debug lines rendered once; per frame we only slice.
  const consoleLines = useMemo(
    () =>
      (replay.events ?? [])
        .filter((e) => e.type !== "paint")
        .map((e) => ({
          turn: e.turn,
          text:
            e.type === "console"
              ? `[${participantLabel(replay, e.robot)}] ${e.text ?? ""}`
              : e.type === "robot_error"
                ? `[${participantLabel(replay, e.robot)}] ERROR ${e.error ?? ""}\n${e.stackTrace ?? ""}`
                : `[${participantLabel(replay, e.robot)}] ${Object.entries(
                    e.properties ?? {},
                  )
                    .map(([k, v]) => `${k}=${v}`)
                    .join(" ")}${e.truncated ? " [truncated]" : ""}`,
        })),
    [replay],
  );
  const visibleConsole = useMemo(() => {
    if (!current) return { text: "", omitted: 0 };
    const upTo = consoleLines.filter((l) => l.turn <= current.turn + 1);
    const tail = upTo.slice(-CONSOLE_TAIL_LINES);
    return {
      text: tail.map((l) => l.text).join("\n"),
      omitted: upTo.length - tail.length,
    };
  }, [consoleLines, current]);

  const seekTurn = useCallback(
    (turn: number) => {
      if (replay.frames.length === 0) return;
      let lo = 0;
      let hi = replay.frames.length - 1;
      while (lo < hi) {
        const mid = Math.ceil((lo + hi) / 2);
        if (replay.frames[mid].turn <= turn) lo = mid;
        else hi = mid - 1;
      }
      let best = lo;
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
      setFrame((currentFrame) =>
        Math.min(
          Math.max(0, currentFrame + delta),
          Math.max(0, replay.frames.length - 1),
        ),
      );
    },
    [replay.frames.length],
  );

  // Backing store follows display size × DPR (capped), not a fixed
  // 2× battlefield (F11).
  useEffect(() => {
    const canvas = canvasRef.current;
    if (!canvas || typeof ResizeObserver === "undefined") return;
    const resize = () => {
      const displayWidth = canvas.clientWidth || width;
      const dpr = Math.min(2, window.devicePixelRatio || 1);
      const backing = Math.round(
        Math.min(2400, Math.max(400, displayWidth * dpr)),
      );
      if (canvas.width !== backing) {
        canvas.width = backing;
        canvas.height = Math.round((backing * height) / width);
        setCanvasVersion((v) => v + 1);
      }
    };
    resize();
    const observer = new ResizeObserver(resize);
    observer.observe(canvas);
    return () => observer.disconnect();
  }, [width, height]);

  useEffect(() => {
    if (canvasRef.current) {
      draw(canvasRef.current, replay, frame, framePaint);
    }
  }, [replay, frame, framePaint, canvasVersion]);

  useEffect(() => {
    if (initialPlaying !== null) {
      setPlaying(initialPlaying);
    } else if (
      !window.matchMedia("(prefers-reduced-motion: reduce)").matches
    ) {
      setPlaying(true);
    }
    // Mount only: round changes remount with preserved state in the URL.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  useEffect(() => {
    if (!playing || replay.frames.length < 2) return;
    // requestAnimationFrame with timestamp catch-up: under load we
    // advance multiple frames instead of drifting slow (F5). Each
    // frame spans `stride` turns; 1× is TURNS_PER_SECOND turns/s.
    const intervalMs = (replay.stride * 1000) / (TURNS_PER_SECOND * speed);
    let raf = 0;
    let last: number | null = null;
    let remainder = 0;
    const tick = (now: number) => {
      if (last !== null) {
        remainder += now - last;
        const advance = Math.floor(remainder / intervalMs);
        if (advance > 0) {
          remainder -= advance * intervalMs;
          setFrame((currentFrame) => {
            const nextFrame = currentFrame + advance;
            if (nextFrame >= replay.frames.length - 1) {
              setPlaying(false);
              return replay.frames.length - 1;
            }
            return nextFrame;
          });
        }
      }
      last = now;
      raf = window.requestAnimationFrame(tick);
    };
    raf = window.requestAnimationFrame(tick);
    return () => window.cancelAnimationFrame(raf);
  }, [playing, speed, replay.frames.length, replay.stride]);

  // Shortcuts are scoped to this container (canvas/controls), never
  // global: Space on a focused button/link and arrows/Home/End for
  // page scrolling elsewhere must keep their native behavior.
  const onKeyDown = (event: React.KeyboardEvent) => {
    if (event.ctrlKey || event.metaKey || event.altKey) return;
    const target = event.target as HTMLElement;
    if (["INPUT", "SELECT", "TEXTAREA"].includes(target.tagName)) return;
    if (event.key === " ") {
      // Let focused buttons/links activate natively.
      if (target.closest("button, a")) return;
      event.preventDefault();
      setPlaying((value) => !value);
    } else if (event.key === "ArrowRight") {
      event.preventDefault();
      step(1);
    } else if (event.key === "ArrowLeft") {
      event.preventDefault();
      step(-1);
    } else if (event.key === "Home") {
      event.preventDefault();
      setPlaying(false);
      setFrame(0);
    } else if (event.key === "End") {
      event.preventDefault();
      setPlaying(false);
      setFrame(Math.max(0, replay.frames.length - 1));
    }
  };

  const navigate = (round: number, stride: number) => {
    if (!battleId) return;
    const params = new URLSearchParams({
      round: String(round),
      speed: String(speed),
      paused: playing ? "0" : "1",
    });
    if (stride === 1) params.set("detail", "full");
    router.push(`/battles/${battleId}?${params}`);
  };

  return (
    <div className="stack" onKeyDown={onKeyDown}>
      <canvas
        ref={canvasRef}
        width={width * 2}
        height={height * 2}
        className="battle-canvas"
        role="img"
        tabIndex={0}
        aria-label={`Battle replay, round ${replay.round}: ${replay.participants
          .map((name) => participantLabel(replay, name))
          .join(" versus ")}. Focus here and press Space to play or pause, arrow keys to step.`}
      />
      {(replay.schemaVersion ?? 1) < 2 ? (
        <p className="muted">
          This is an older recording (schema v{replay.schemaVersion ?? 1}):
          console, paint, and debug data were not captured.
        </p>
      ) : null}
      <div className="row viz-controls">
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
        <span className="muted viz-status">
          Round {replay.round}/{replay.rounds}
          {current ? ` · turn ${current.turn}/${lastTurn}` : ""}
          {roundEnded
            ? roundEnded.winner
              ? ` · round winner ${participantLabel(replay, roundEnded.winner)}`
              : " · round drawn"
            : ""}
        </span>
        {battleId && replay.rounds > 1 ? (
          <label>
            Round{" "}
            <select
              value={replay.round}
              onChange={(event) =>
                navigate(Number(event.target.value), replay.stride)
              }
            >
              {Array.from({ length: replay.rounds }, (_, i) => i + 1).map(
                (round) => (
                  <option key={round} value={round}>
                    {round}
                  </option>
                ),
              )}
            </select>
          </label>
        ) : null}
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
        {battleId ? (
          <button
            type="button"
            className="button secondary"
            aria-pressed={replay.stride === 1}
            onClick={() =>
              navigate(replay.round, replay.stride === 1 ? 2 : 1)
            }
          >
            {replay.stride === 1
              ? "Full detail (every turn)"
              : "Full detail (every turn) off"}
          </button>
        ) : null}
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
            key={`${timelineEventTurn(death)}-${death.robot}-${index}`}
            type="button"
            className="button secondary"
            onClick={() => seekTurn(timelineEventTurn(death))}
          >
            ☠ {participantLabel(replay, death.robot ?? "")} @
            {timelineEventTurn(death)}
          </button>
        ))}
      </div>
      {paintRobots.length > 0 ? (
        <div className="row viz-controls">
          <span className="muted">Paint overlay:</span>
          {paintRobots.map((robot) => (
            <label className="checkbox" key={robot}>
              <input
                type="checkbox"
                checked={!hiddenPaintSet.has(robot)}
                onChange={(event) =>
                  setHiddenPaint((hidden) =>
                    event.target.checked
                      ? hidden.filter((r) => r !== robot)
                      : [...hidden, robot],
                  )
                }
              />{" "}
              {participantLabel(replay, robot)}
            </label>
          ))}
          {paintTruncated ? (
            <span className="muted">
              Paint capture hit its cap; later paint was dropped.
            </span>
          ) : null}
        </div>
      ) : null}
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
        aria-valuetext={
          current ? `turn ${current.turn} of ${lastTurn}` : undefined
        }
      />
      <p className="muted">
        Keyboard (when the replay is focused): Space play/pause, ←/→ step,
        Home/End jump to start/end.
      </p>
      {markers.length > 0 && lastTurn > 0 ? (
        <>
          <div
            aria-label="Event markers"
            className="event-markers"
          >
            {markers.map((marker) => (
              <button
                key={marker.key}
                type="button"
                title={marker.label}
                aria-label={`Seek: ${marker.label}`}
                onClick={() => seekTurn(marker.turn)}
                style={{
                  position: "absolute",
                  left: `${Math.min(100, (marker.turn / lastTurn) * 100)}%`,
                  transform: "translateX(-50%)",
                  background: "none",
                  border: "none",
                  cursor: "pointer",
                  padding: 0,
                  width: "1.5rem",
                  height: "1.5rem",
                  minHeight: "1.5rem",
                  color: marker.color,
                }}
              >
                {marker.glyph}
              </button>
            ))}
          </div>
          <p className="muted">
            Markers: ☠ death · ⚠ robot error · ⏭ skipped turns (aggregated
            per robot) · 🏁 round end.
          </p>
        </>
      ) : null}
      {current ? (
        <ResponsiveTable label="Battle replay statistics">
          <table>
          <thead>
            <tr>
              <th scope="col">Robot</th>
              <th className="num" scope="col">Energy</th>
              <th className="num" scope="col">Gun heat</th>
              <th className="num" scope="col">Battle score (cumulative)</th>
              <th className="num" scope="col">Velocity</th>
              <th className="num" scope="col">Position</th>
              <th className="num" scope="col">Headings (body/gun/radar)</th>
            </tr>
          </thead>
          <tbody>
            {current.robots.map((robot) => {
              const death = deathCauseByRobot.get(robot.name);
              const cause =
                death && death.turn <= current.turn ? death.cause : undefined;
              return (
              <tr key={robot.name}>
                <td>
                  <span
                    aria-hidden="true"
                    style={{
                      display: "inline-block",
                      width: "0.8em",
                      height: "0.8em",
                      marginRight: "0.4em",
                      border: "1px solid currentColor",
                      background:
                        robot.colors?.body ??
                        COLORS[
                          Math.max(
                            0,
                            replay.participants.indexOf(robot.name),
                          ) % COLORS.length
                        ],
                    }}
                  />
                  {participantLabel(replay, robot.name)}
                  {robot.alive
                    ? ""
                    : ` (dead${cause ? `: ${cause}` : ""})`}
                </td>
                <td className="num">{Math.max(0, robot.energy).toFixed(1)}</td>
                <td className="num">
                  {robot.gunHeat.toFixed(2)}
                  {robot.gunHeat > 0 ? " 🔥" : ""}
                </td>
                <td className="num">{robot.score.toFixed(0)}</td>
                <td className="num">{robot.velocity.toFixed(1)}</td>
                <td className="num">
                  {robot.x.toFixed(0)}, {robot.y.toFixed(0)}
                </td>
                <td className="num">
                  {robot.heading.toFixed(0)}° / {robot.gunHeading.toFixed(0)}
                  ° / {robot.radarHeading.toFixed(0)}°
                </td>
              </tr>
              );
            })}
          </tbody>
        </table>
          </ResponsiveTable>
      ) : (
        <p className="muted empty-state">No frames recorded for this round.</p>
      )}
      {replay.battleResults && replay.battleResults.length > 0 ? (
        <p className="muted">
          Final battle score:{" "}
          {replay.battleResults
            .map(
              (result) =>
                `${participantLabel(replay, result.robotName)} ${Math.round(
                  result.totalScore,
                )}`,
            )
            .join(" · ")}
        </p>
      ) : null}
      {events.length > 0 ? (
        <div className="stack">
          <label>
            Events{" "}
            <select
              value={eventFilter}
              onChange={(event) => {
                setEventFilter(event.target.value);
                setVisibleEvents(EVENT_PAGE);
              }}
            >
              <option value="all">All ({events.length})</option>
              {[...eventCounts.entries()].map(([type, count]) => (
                <option key={type} value={type}>
                  {humanizeEventType(type)} ({count})
                </option>
              ))}
            </select>
          </label>
          {replay.timelineTruncated ? (
            <p className="muted">
              This round had more events than the replay cap; deaths,
              errors, and the round end were kept, some routine events
              were dropped.
            </p>
          ) : null}
          <div
            className="event-list"
            role="region"
            aria-label="Timeline events"
            tabIndex={0}
          >
            {filteredEvents.slice(0, visibleEvents).map((event, index) => (
              <div
                className="event-row"
                key={`${event.type}-${timelineEventTurn(event)}-${index}`}
              >
                <button
                  type="button"
                  className="button secondary turn-button"
                  onClick={() => seekTurn(timelineEventTurn(event))}
                >
                  Turn {timelineEventTurn(event)}
                </button>
                <span>{eventLabel(replay, event)}</span>
              </div>
            ))}
          </div>
          {filteredEvents.length > visibleEvents ? (
            <button
              type="button"
              className="button secondary"
              onClick={() =>
                setVisibleEvents((count) => count + EVENT_PAGE * 2)
              }
            >
              Show more events ({visibleEvents} of {filteredEvents.length}{" "}
              shown)
            </button>
          ) : null}
        </div>
      ) : null}
      {current && visibleConsole.text ? (
        <div className="stack">
          <h3>Robot console</h3>
          {replay.captureTruncated ? (
            <p className="muted">
              Capture data truncated at the server cap for this round.
            </p>
          ) : null}
          {visibleConsole.omitted > 0 ? (
            <p className="muted">
              Showing the latest {CONSOLE_TAIL_LINES} lines;{" "}
              {visibleConsole.omitted} earlier lines omitted.
            </p>
          ) : null}
          <pre className="console-output">
            {visibleConsole.text}
          </pre>
        </div>
      ) : null}
    </div>
  );
}
