import type { ReactNode } from "react";

import { parseMarkdown, type Inline } from "@/lib/markdown";

function renderInline(nodes: Inline[]): ReactNode {
  return nodes.map((node, index) => {
    switch (node.type) {
      case "text":
        return node.text;
      case "code":
        return <code key={index}>{node.text}</code>;
      case "strong":
        return <strong key={index}>{renderInline(node.children)}</strong>;
      case "em":
        return <em key={index}>{renderInline(node.children)}</em>;
      case "link":
        return (
          <a
            key={index}
            href={node.href}
            rel="noopener noreferrer nofollow ugc"
            target={node.href.startsWith("mailto:") ? undefined : "_blank"}
          >
            {renderInline(node.children)}
          </a>
        );
    }
  });
}

/** Safe author-markdown rendering: AST to React elements, no raw HTML. */
export function Markdown({ source }: { source: string }) {
  const blocks = parseMarkdown(source);
  return (
    <div className="markdown">
      {blocks.map((block, index) => {
        switch (block.type) {
          case "heading": {
            // Page already has an h1/h2; demote author headings.
            const level = Math.min(block.level + 2, 6);
            const Tag = `h${level}` as "h3" | "h4" | "h5" | "h6";
            return <Tag key={index}>{renderInline(block.children)}</Tag>;
          }
          case "paragraph":
            return <p key={index}>{renderInline(block.children)}</p>;
          case "blockquote":
            return (
              <blockquote key={index}>
                {renderInline(block.children)}
              </blockquote>
            );
          case "code":
            return (
              <pre key={index}>
                <code>{block.text}</code>
              </pre>
            );
          case "rule":
            return <hr key={index} />;
          case "list": {
            const items = block.items.map((item, itemIndex) => (
              <li key={itemIndex}>{renderInline(item)}</li>
            ));
            return block.ordered ? (
              <ol key={index}>{items}</ol>
            ) : (
              <ul key={index}>{items}</ul>
            );
          }
        }
      })}
    </div>
  );
}
