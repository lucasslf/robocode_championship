/**
 * Minimal, safe markdown for author robot pages (#224).
 *
 * No raw HTML ever: source is parsed into a small AST and rendered
 * as React elements (components/Markdown.tsx), so markup in the
 * source is inert text. Links only allow http/https/mailto.
 * Supported: headings, paragraphs, bold/italic, inline + fenced
 * code, links, lists, blockquotes, horizontal rules.
 */

export type Inline =
  | { type: "text"; text: string }
  | { type: "strong"; children: Inline[] }
  | { type: "em"; children: Inline[] }
  | { type: "code"; text: string }
  | { type: "link"; href: string; children: Inline[] };

export type Block =
  | { type: "heading"; level: number; children: Inline[] }
  | { type: "paragraph"; children: Inline[] }
  | { type: "list"; ordered: boolean; items: Inline[][] }
  | { type: "blockquote"; children: Inline[] }
  | { type: "code"; text: string }
  | { type: "rule" };

export const MAX_AUTHOR_MARKDOWN_CHARS = 20000;

const SAFE_LINK = /^(https?:\/\/|mailto:)[^\s)]+$/i;

/**
 * Next-occurrence index for every delimiter the inline grammar
 * cares about: `next.star[i]` is the first `*` at or after `i`, or
 * -1. Built in one reverse pass so each construct attempt below is
 * O(1) — a failed opener never rescans the rest of the input.
 * (The previous regex-per-step parser was ~cubic on unclosed `[`
 * runs, which stalled SSR for the whole web tier: GHSA-m6x2-mr5c-v6pg.)
 */
interface NextIndex {
  backtick: Int32Array;
  bracket: Int32Array;
  paren: Int32Array;
  star: Int32Array;
  underscore: Int32Array;
  newline: Int32Array;
  whitespace: Int32Array;
}

function buildNextIndex(source: string): NextIndex {
  const n = source.length;
  // Two sentinel slots so lookups at i+1 / i+2 never need bounds checks.
  const make = () => new Int32Array(n + 2).fill(-1);
  const next: NextIndex = {
    backtick: make(),
    bracket: make(),
    paren: make(),
    star: make(),
    underscore: make(),
    newline: make(),
    whitespace: make(),
  };
  for (let i = n - 1; i >= 0; i--) {
    const ch = source[i];
    next.backtick[i] = ch === "`" ? i : next.backtick[i + 1];
    next.bracket[i] = ch === "]" ? i : next.bracket[i + 1];
    next.paren[i] = ch === ")" ? i : next.paren[i + 1];
    next.star[i] = ch === "*" ? i : next.star[i + 1];
    next.underscore[i] = ch === "_" ? i : next.underscore[i + 1];
    next.newline[i] = ch === "\n" ? i : next.newline[i + 1];
    next.whitespace[i] =
      ch === " " ||
      ch === "\t" ||
      ch === "\n" ||
      ch === "\r" ||
      ch === "\f" ||
      ch === "\v" ||
      (ch > "\u007f" && /\s/.test(ch))
        ? i
        : next.whitespace[i + 1];
  }
  return next;
}

/**
 * Single-pass inline tokenizer over source[start..end). The earliest
 * construct wins; a delimiter that does not open a valid construct
 * is literal text and scanning resumes one character later. Content
 * rules match the original grammar: code/link-text/strong content
 * may not contain their closing delimiter, emphasis may not span a
 * newline, link targets may not contain whitespace or `)`.
 */
function parseInlineRange(
  source: string,
  start: number,
  end: number,
  next: NextIndex,
): Inline[] {
  const out: Inline[] = [];
  let textStart = start;
  let i = start;
  const flushText = (upto: number) => {
    if (upto > textStart) {
      out.push({ type: "text", text: source.slice(textStart, upto) });
    }
  };
  while (i < end) {
    const ch = source[i];
    if (ch === "`") {
      const close = next.backtick[i + 1];
      if (close > i + 1 && close < end) {
        flushText(i);
        out.push({ type: "code", text: source.slice(i + 1, close) });
        i = close + 1;
        textStart = i;
        continue;
      }
    } else if (ch === "[") {
      const closeBracket = next.bracket[i + 1];
      if (
        closeBracket > i + 1 &&
        closeBracket + 1 < end &&
        source[closeBracket + 1] === "("
      ) {
        const urlStart = closeBracket + 2;
        const closeParen = next.paren[urlStart];
        const firstSpace = next.whitespace[urlStart];
        if (
          closeParen > urlStart &&
          closeParen < end &&
          (firstSpace === -1 || firstSpace >= closeParen)
        ) {
          flushText(i);
          const href = source.slice(urlStart, closeParen);
          if (SAFE_LINK.test(href)) {
            out.push({
              type: "link",
              href,
              children: parseInlineRange(source, i + 1, closeBracket, next),
            });
          } else {
            // Unsafe scheme: keep the label as inert text, drop the target.
            out.push({
              type: "text",
              text: source.slice(i + 1, closeBracket),
            });
          }
          i = closeParen + 1;
          textStart = i;
          continue;
        }
      }
    } else if (ch === "*") {
      if (source[i + 1] === "*") {
        const close = next.star[i + 2];
        if (close > i + 2 && close + 1 < end && source[close + 1] === "*") {
          flushText(i);
          out.push({
            type: "strong",
            children: parseInlineRange(source, i + 2, close, next),
          });
          i = close + 2;
          textStart = i;
          continue;
        }
      }
      const close = next.star[i + 1];
      const firstNewline = next.newline[i + 1];
      if (
        close > i + 1 &&
        close < end &&
        (firstNewline === -1 || firstNewline >= close)
      ) {
        flushText(i);
        out.push({
          type: "em",
          children: parseInlineRange(source, i + 1, close, next),
        });
        i = close + 1;
        textStart = i;
        continue;
      }
    } else if (ch === "_") {
      const close = next.underscore[i + 1];
      const firstNewline = next.newline[i + 1];
      if (
        close > i + 1 &&
        close < end &&
        (firstNewline === -1 || firstNewline >= close)
      ) {
        flushText(i);
        out.push({
          type: "em",
          children: parseInlineRange(source, i + 1, close, next),
        });
        i = close + 1;
        textStart = i;
        continue;
      }
    }
    i++;
  }
  flushText(end);
  return out;
}

export function parseInline(source: string): Inline[] {
  return parseInlineRange(source, 0, source.length, buildNextIndex(source));
}

export function parseMarkdown(source: string): Block[] {
  const lines = source.replace(/\r\n?/g, "\n").split("\n");
  const blocks: Block[] = [];
  let i = 0;
  while (i < lines.length) {
    const line = lines[i];
    if (!line.trim()) {
      i++;
      continue;
    }
    if (line.trimStart().startsWith("```")) {
      const body: string[] = [];
      i++;
      while (i < lines.length && !lines[i].trimStart().startsWith("```")) {
        body.push(lines[i]);
        i++;
      }
      i++; // closing fence (or EOF)
      blocks.push({ type: "code", text: body.join("\n") });
      continue;
    }
    const heading = line.match(/^(#{1,6})\s+(.*)$/);
    if (heading) {
      blocks.push({
        type: "heading",
        level: heading[1].length,
        children: parseInline(heading[2].trim()),
      });
      i++;
      continue;
    }
    if (/^\s*(-{3,}|\*{3,}|_{3,})\s*$/.test(line)) {
      blocks.push({ type: "rule" });
      i++;
      continue;
    }
    if (/^\s*>\s?/.test(line)) {
      const body: string[] = [];
      while (i < lines.length && /^\s*>\s?/.test(lines[i])) {
        body.push(lines[i].replace(/^\s*>\s?/, ""));
        i++;
      }
      blocks.push({
        type: "blockquote",
        children: parseInline(body.join(" ")),
      });
      continue;
    }
    const item = line.match(/^\s*(?:[-*+]|(\d+)[.)])\s+(.*)$/);
    if (item) {
      const ordered = item[1] !== undefined;
      const items: Inline[][] = [];
      while (i < lines.length) {
        const next = lines[i].match(/^\s*(?:[-*+]|(\d+)[.)])\s+(.*)$/);
        if (!next || (next[1] !== undefined) !== ordered) break;
        items.push(parseInline(next[2]));
        i++;
      }
      blocks.push({ type: "list", ordered, items });
      continue;
    }
    const body = [line.trim()];
    i++;
    while (
      i < lines.length &&
      lines[i].trim() &&
      !/^(#{1,6})\s+/.test(lines[i]) &&
      !/^\s*(?:[-*+]|\d+[.)])\s+/.test(lines[i]) &&
      !/^\s*>/.test(lines[i]) &&
      !lines[i].trimStart().startsWith("```")
    ) {
      body.push(lines[i].trim());
      i++;
    }
    blocks.push({ type: "paragraph", children: parseInline(body.join(" ")) });
  }
  return blocks;
}
