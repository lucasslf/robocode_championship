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

export function parseInline(source: string): Inline[] {
  const out: Inline[] = [];
  let rest = source;
  const pushText = (text: string) => {
    if (text) out.push({ type: "text", text });
  };
  while (rest.length > 0) {
    const match =
      rest.match(/`([^`]+)`/) ??
      rest.match(/\[([^\]]+)\]\(([^)\s]+)\)/) ??
      rest.match(/\*\*([^*]+)\*\*/) ??
      rest.match(/\*([^*\n]+)\*/) ??
      rest.match(/_([^_\n]+)_/);
    if (!match || match.index === undefined) {
      pushText(rest);
      break;
    }
    // Only treat the earliest construct; re-scan if a later pattern
    // matched first in priority but not position.
    const candidates = [
      rest.indexOf("`"),
      rest.indexOf("["),
      rest.indexOf("*"),
      rest.indexOf("_"),
    ].filter((i) => i >= 0);
    const earliest = Math.min(...candidates);
    if (match.index > earliest) {
      pushText(rest.slice(0, earliest + 1));
      rest = rest.slice(earliest + 1);
      continue;
    }
    pushText(rest.slice(0, match.index));
    const [whole, a, b] = match;
    if (whole.startsWith("`")) {
      out.push({ type: "code", text: a });
    } else if (whole.startsWith("[")) {
      if (SAFE_LINK.test(b)) {
        out.push({ type: "link", href: b, children: parseInline(a) });
      } else {
        pushText(a);
      }
    } else if (whole.startsWith("**")) {
      out.push({ type: "strong", children: parseInline(a) });
    } else {
      out.push({ type: "em", children: parseInline(a) });
    }
    rest = rest.slice(match.index + whole.length);
  }
  return out;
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
