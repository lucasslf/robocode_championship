"use client";

import { useEffect, useRef, useState } from "react";
import { ResponsiveTable } from "./ResponsiveTable";

import type { BattleReplay } from "@/lib/api";

const COLORS = ["#1a5276", "#922b21", "#1e8449", "#7d6608", "#6c3483", "#117a65"];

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
  // Robocode headings: 0 = north, clockwise, in degrees.
  const dir = (heading: number) => {
    const rad = (heading * Math.PI) / 180;
    return { dx: Math.sin(rad), dy: -Math.cos(rad) };
  };

  // Schema v2 paint ops: latest paint event per robot at or
  // before this frame, battlefield coords (y up).
  const paintByRobot = new Map<string, NonNullable<BattleReplay["events"]>[number]>();
  for (const event of replay.events ?? []) {
    if (event.type === "paint" && event.turn <= frame.turn + 1) {
      paintByRobot.set(event.robot, event);
    }
  }
  for (const event of paintByRobot.values()) {
    for (const op of event.ops ?? []) {
      ctx.strokeStyle = op.color ?? colorFor(event.robot);
      ctx.fillStyle = op.color ?? colorFor(event.robot);
      ctx.lineWidth = op.width ?? 1;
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
        ctx.ellipse(px((op.x ?? 0) + (op.w ?? 0) / 2),
          py((op.y ?? 0) + (op.h ?? 0) / 2),
          Math.abs((op.w ?? 0) * scale) / 2,
          Math.abs((op.h ?? 0) * scale) / 2, 0,
          op.op === "arc" ? -(((op.start ?? 0) + (op.extent ?? 0)) * Math.PI) / 180 : 0,
          op.op === "arc" ? -((op.start ?? 0) * Math.PI) / 180 : Math.PI * 2);
        if (op.fill) ctx.fill(); else ctx.stroke();
      } else if (op.op === "polygon" || op.op === "polyline") {
        (op.points ?? []).forEach(([x, y], i) => {
          if (i === 0) ctx.moveTo(px(x), py(y)); else ctx.lineTo(px(x), py(y));
        });
        if (op.op === "polygon") ctx.closePath();
        if (op.fill) ctx.fill(); else ctx.stroke();
      } else if (op.op === "text" && op.text) {
        ctx.font = "12px system-ui, sans-serif";
        ctx.textAlign = "left";
        ctx.fillText(op.text, px(op.x ?? 0), py(op.y ?? 0));
      }
    }
  }
  ctx.lineWidth = 1;

  const bulletColor = (owner: string) =>
    frame.robots.find((r) => r.name === owner)?.colors?.bullet
    ?? colorFor(owner);
  for (const bullet of frame.bullets) {
    ctx.fillStyle = bulletColor(bullet.owner);
    ctx.beginPath();
    ctx.arc(px(bullet.x), py(bullet.y), Math.max(2, bullet.power * 1.6), 0, Math.PI * 2);
    ctx.fill();
  }

  const robotSize = (replay.config.robotSize || 36) * scale;
  for (const robot of frame.robots) {
    const color = robot.colors?.body ?? colorFor(robot.name);
    const x = px(robot.x);
    const y = py(robot.y);
    ctx.save();
    ctx.globalAlpha = robot.alive ? 1 : 0.3;
    // Radar sweep line.
    const radar = dir(robot.radarHeading);
    ctx.strokeStyle = robot.colors?.radar ?? robot.colors?.scan
      ?? "rgba(255,255,255,0.35)";
    ctx.beginPath();
    ctx.moveTo(x, y);
    ctx.lineTo(x + radar.dx * robotSize * 1.6, y + radar.dy * robotSize * 1.6);
    ctx.stroke();
    // Body.
    const body = dir(robot.heading);
    ctx.translate(x, y);
    ctx.rotate(Math.atan2(body.dy, body.dx));
    ctx.fillStyle = color;
    ctx.fillRect(-robotSize / 2, -robotSize / 2, robotSize, robotSize);
    ctx.strokeStyle = "#fff";
    ctx.strokeRect(-robotSize / 2, -robotSize / 2, robotSize, robotSize);
    ctx.restore();
    // Gun.
    const gun = dir(robot.gunHeading);
    ctx.strokeStyle = robot.colors?.gun ?? "#fff";
    ctx.lineWidth = 3;
    ctx.beginPath();
    ctx.moveTo(x, y);
    ctx.lineTo(x + gun.dx * robotSize * 0.9, y + gun.dy * robotSize * 0.9);
    ctx.stroke();
    ctx.lineWidth = 1;
    // Name + energy.
    ctx.fillStyle = "#fff";
    const displayScale = canvas.clientWidth
      ? canvas.clientWidth / canvas.width
      : 1;
    const labelPx = Math.min(30, Math.max(12, Math.round(12 / displayScale)));
    ctx.font = `${labelPx}px system-ui, sans-serif`;
    ctx.textAlign = "center";
    ctx.fillText(
      `${robot.name} · ${Math.max(0, robot.energy).toFixed(0)}`,
      x,
      y - robotSize / 2 - 6,
    );
  }
}

export function BattleVisualizer({ replay }: { replay: BattleReplay }) {
  const canvasRef = useRef<HTMLCanvasElement>(null);
  const [frame, setFrame] = useState(0);
  const [playing, setPlaying] = useState(true);
  const [speed, setSpeed] = useState(1);
  const width = replay.config.battlefieldWidth || 800;
  const height = replay.config.battlefieldHeight || 600;

  useEffect(() => {
    if (canvasRef.current) draw(canvasRef.current, replay, frame);
  }, [replay, frame]);

  useEffect(() => {
    if (!playing || replay.frames.length < 2) return;
    const timer = window.setInterval(() => {
      setFrame((current) => {
        if (current >= replay.frames.length - 1) {
          setPlaying(false);
          return current;
        }
        return current + 1;
      });
    }, 1000 / (30 * speed));
    return () => window.clearInterval(timer);
  }, [playing, speed, replay.frames.length]);

  const current = replay.frames[frame];
  return (
    <div className="stack">
      <canvas
        ref={canvasRef}
        width={width}
        height={height}
        className="battle-canvas"
        role="img"
        aria-label={`Battle replay, round ${replay.round}: ${replay.participants.join(" versus ")}`}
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
        <span className="muted">
          Round {replay.round}/{replay.rounds}
          {current ? ` · turn ${current.turn}` : ""}
        </span>
        <label>
          Speed{" "}
          <select
            value={speed}
            onChange={(event) => setSpeed(Number(event.target.value))}
          >
            <option value={0.5}>0.5×</option>
            <option value={1}>1×</option>
            <option value={2}>2×</option>
            <option value={4}>4×</option>
          </select>
        </label>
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
      {current ? (
        <ResponsiveTable label="Battle replay statistics">
          <table>
          <thead>
            <tr><th scope="col">Robot</th><th scope="col">Energy</th><th scope="col">Score</th><th scope="col">Velocity</th></tr>
          </thead>
          <tbody>
            {current.robots.map((robot) => (
              <tr key={robot.name}>
                <td>{robot.name}{robot.alive ? "" : " (dead)"}</td>
                <td>{Math.max(0, robot.energy).toFixed(1)}</td>
                <td>{robot.score.toFixed(0)}</td>
                <td>{robot.velocity.toFixed(1)}</td>
              </tr>
            ))}
          </tbody>
        </table>
          </ResponsiveTable>
      ) : (
        <p className="muted">No frames recorded for this round.</p>
      )}
      {current && (replay.events ?? []).some(
        (e) => e.type !== "paint" && e.turn <= current.turn + 1) ? (
        <div className="stack">
          <h3>Robot console</h3>
          <pre style={{ maxHeight: 240, overflow: "auto", whiteSpace: "pre-wrap" }}>
            {(replay.events ?? [])
              .filter((e) => e.type !== "paint" && e.turn <= current.turn + 1)
              .map((e) => e.type === "console"
                ? `[${e.robot}] ${e.text ?? ""}`
                : e.type === "robot_error"
                  ? `[${e.robot}] ERROR ${e.error ?? ""}\n${e.stackTrace ?? ""}`
                  : `[${e.robot}] ${Object.entries(e.properties ?? {})
                      .map(([k, v]) => `${k}=${v}`).join(" ")}`)
              .join("\n")}
          </pre>
        </div>
      ) : null}
    </div>
  );
}
