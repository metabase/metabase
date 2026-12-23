import type { Node as ProseMirrorNode } from "@tiptap/pm/model";

import { ID_ATTRIBUTE_NAME } from "../NodeIds";

export interface TableOfContentsEntry {
  /** The `_id` of the heading, or `null` for a heading that has no id yet. */
  id: string | null;
  /** The position of the heading in the document. */
  pos: number;
  text: string;
  /** The indent of the entry. The highest heading level in the document has depth 0. */
  depth: number;
}

/**
 * Returns one entry for each heading in `doc` that has text, in document order.
 */
export const getTableOfContentsEntries = (
  doc: ProseMirrorNode,
): TableOfContentsEntry[] => {
  const headings: {
    id: string | null;
    pos: number;
    text: string;
    level: number;
  }[] = [];

  doc.descendants((node, pos) => {
    if (node.type.name !== "heading") {
      return !node.isTextblock;
    }
    const text = node.textContent.trim();
    if (text.length > 0) {
      const id: unknown = node.attrs[ID_ATTRIBUTE_NAME];
      const level: unknown = node.attrs.level;
      headings.push({
        id: typeof id === "string" ? id : null,
        pos,
        text,
        level: typeof level === "number" ? level : 1,
      });
    }
    return false;
  });

  const topLevel = Math.min(...headings.map((heading) => heading.level));

  return headings.map(({ level, ...heading }) => ({
    ...heading,
    depth: level - topLevel,
  }));
};
