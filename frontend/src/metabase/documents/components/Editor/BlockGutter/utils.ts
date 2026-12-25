import type { Editor } from "@tiptap/core";

export interface HoveredBlock {
  /** Document position of the top-level block */
  pos: number;
  /** Vertical center of the first line of the block, relative to the container */
  top: number;
  /** Left edge of the block, relative to the container */
  left: number;
}

interface BlockAtY {
  pos: number;
  element: HTMLElement;
}

/**
 * Finds the top-level block at the vertical position `clientY`. A position
 * between two blocks gives the nearer block, and a position above or below
 * all blocks gives the first or the last block.
 */
export function findTopLevelBlockAtY(
  editor: Editor,
  clientY: number,
): BlockAtY | null {
  const { doc } = editor.state;
  let previous: (BlockAtY & { bottom: number }) | null = null;
  let pos = 0;

  for (let index = 0; index < doc.childCount; index++) {
    const element = editor.view.nodeDOM(pos);
    if (element instanceof HTMLElement) {
      const { top, bottom } = element.getBoundingClientRect();
      if (clientY < bottom) {
        const isNearerToPrevious =
          previous !== null && clientY - previous.bottom < top - clientY;
        return isNearerToPrevious ? previous : { pos, element };
      }
      previous = { pos, element, bottom };
    }
    pos += doc.child(index).nodeSize;
  }

  return previous;
}

/**
 * Document position of the start of the first line of text of the block at
 * `pos`, or `null` when the block does not start with text (a chart).
 */
function getFirstLinePos(editor: Editor, pos: number): number | null {
  let node = editor.state.doc.nodeAt(pos);
  let linePos = pos + 1;
  while (node && !node.isTextblock && !node.type.spec.isolating) {
    node = node.firstChild;
    linePos++;
  }
  return node?.isTextblock ? linePos : null;
}

const BLOCK_WITHOUT_TEXT_OFFSET = 16;

/** The top-level block at `clientY`, with the position of its gutter in `container` */
export function getHoveredBlock(
  editor: Editor,
  container: HTMLElement,
  clientY: number,
): HoveredBlock | null {
  const block = findTopLevelBlockAtY(editor, clientY);
  if (!block) {
    return null;
  }

  const blockRect = block.element.getBoundingClientRect();
  const containerRect = container.getBoundingClientRect();
  const firstLinePos = getFirstLinePos(editor, block.pos);
  let centerY = blockRect.top + BLOCK_WITHOUT_TEXT_OFFSET;
  if (firstLinePos !== null) {
    const firstLine = editor.view.coordsAtPos(firstLinePos);
    centerY = (firstLine.top + firstLine.bottom) / 2;
  }

  return {
    pos: block.pos,
    top: centerY - containerRect.top + container.scrollTop,
    left: blockRect.left - containerRect.left + container.scrollLeft,
  };
}

export function isSameHoveredBlock(
  a: HoveredBlock | null,
  b: HoveredBlock | null,
): boolean {
  if (a === null || b === null) {
    return a === b;
  }
  return a.pos === b.pos && a.top === b.top && a.left === b.left;
}
