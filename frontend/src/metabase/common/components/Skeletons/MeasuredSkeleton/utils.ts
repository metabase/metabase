import { SKELETON_HINT_ATTRIBUTE } from "../constants";

/** One bar or block of a skeleton, positioned within its layer in pixels. */
export type Bone = {
  left: number;
  top: number;
  width: number;
  height: number;
  radius: string;
};

type Box = { left: number; top: number; right: number; bottom: number };

type TextLine = Box & { fontSize: number };

type Measurement = {
  bones: Bone[];
  /** Elements drawn as one block, whose own paint the block replaces. */
  covered: Set<Element>;
};

const TEXT_RADIUS = "var(--mantine-radius-xs)";

/** A text bar's height, as a multiple of the font size. */
const TEXT_BAR_EM = 0.9;

/** Words on a line closer than this share a bar, as a multiple of the font size. */
const WORD_GAP_EM = 0.4;

const MIN_BONE_SIZE = 1;

/** Drawn as one block each: there's no text in them to draw lines for. */
const MEDIA_SELECTOR =
  "canvas, iframe, img, input, meter, picture, progress, select, svg, textarea, video";

const BORDER_SIDES = ["top", "right", "bottom", "left"] as const;

/**
 * Whether a computed color has no alpha. Browsers write one as
 * `rgba(0, 0, 255, 0)`, or as `color(srgb 0 0 1 / 0)` when it comes from
 * `color-mix()` or another color space, where the alpha follows a slash.
 */
export function isTransparent(color: string): boolean {
  if (color === "transparent") {
    return true;
  }
  const channels = color.match(/\(([^)]*)\)/)?.[1];
  if (channels == null) {
    return false;
  }
  if (channels.includes("/")) {
    return parseFloat(channels.split("/")[1]) === 0;
  }
  const legacyChannels = channels.split(",");

  return legacyChannels.length === 4 && parseFloat(legacyChannels[3]) === 0;
}

/**
 * Whether the element paints a background that stands out from `backdrop`,
 * the color behind it, a full border or a shadow. A background the same color
 * as what's behind it, as table cells paint to stay opaque when they stick,
 * isn't seen as a surface.
 */
function hasSurface(style: CSSStyleDeclaration, backdrop: string): boolean {
  // It has no box to paint a background or border on
  if (style.display === "contents") {
    return false;
  }
  const hasBorder = BORDER_SIDES.every((side) => {
    const borderStyle = style.getPropertyValue(`border-${side}-style`);
    const width = style.getPropertyValue(`border-${side}-width`);
    const color = style.getPropertyValue(`border-${side}-color`);

    return (
      borderStyle !== "" &&
      borderStyle !== "none" &&
      parseFloat(width) > 0 &&
      !isTransparent(color)
    );
  });
  const hasBackground =
    !isTransparent(style.backgroundColor) && style.backgroundColor !== backdrop;

  return (
    hasBorder ||
    hasBackground ||
    style.backgroundImage !== "none" ||
    style.boxShadow !== "none"
  );
}

/** The color behind an element: the background of its nearest ancestor that paints one. */
function getBackdrop(element: Element): string {
  for (let node = element.parentElement; node; node = node.parentElement) {
    const color = getComputedStyle(node).backgroundColor;
    if (!isTransparent(color)) {
      return color;
    }
  }
  return "transparent";
}

function isHidden(style: CSSStyleDeclaration): boolean {
  return (
    style.display === "none" ||
    style.visibility === "hidden" ||
    style.opacity === "0"
  );
}

/** A rect's edges as own properties: a `DOMRect`'s are getters, lost to a spread. */
const toBox = ({ left, top, right, bottom }: Box): Box => ({
  left,
  top,
  right,
  bottom,
});

const isVisible = (box: Box) =>
  box.right - box.left >= MIN_BONE_SIZE &&
  box.bottom - box.top >= MIN_BONE_SIZE;

/** The part of `box` inside `clip`, if any of it shows. */
function intersect(box: Box, clip: Box | null): Box | null {
  const clipped =
    clip == null
      ? toBox(box)
      : {
          left: Math.max(box.left, clip.left),
          top: Math.max(box.top, clip.top),
          right: Math.min(box.right, clip.right),
          bottom: Math.min(box.bottom, clip.bottom),
        };

  return isVisible(clipped) ? clipped : null;
}

/** The box of each line the text node's words are laid out on. */
function getTextBoxes(text: Text, range: Range): Box[] {
  const start = text.data.search(/\S/);
  if (start < 0) {
    return [];
  }
  range.setStart(text, start);
  range.setEnd(text, text.data.trimEnd().length);

  // Without layout (a hidden subtree, jsdom) the rects are empty
  return Array.from(range.getClientRects(), toBox).filter(isVisible);
}

/** Merges boxes that sit next to each other on a line into one per run of text. */
function mergeTextLines(lines: TextLine[]): TextLine[] {
  const merged: TextLine[] = [];
  const fromLeft = [...lines].sort((a, b) => a.left - b.left);

  for (const line of fromLeft) {
    const neighbor = merged.find((candidate) => {
      const overlap =
        Math.min(candidate.bottom, line.bottom) -
        Math.max(candidate.top, line.top);
      const shorterHeight = Math.min(
        candidate.bottom - candidate.top,
        line.bottom - line.top,
      );
      const gap = line.left - candidate.right;
      const maxGap = Math.max(candidate.fontSize, line.fontSize) * WORD_GAP_EM;

      return overlap >= shorterHeight / 2 && gap <= maxGap;
    });

    if (neighbor) {
      neighbor.left = Math.min(neighbor.left, line.left);
      neighbor.top = Math.min(neighbor.top, line.top);
      neighbor.right = Math.max(neighbor.right, line.right);
      neighbor.bottom = Math.max(neighbor.bottom, line.bottom);
      neighbor.fontSize = Math.max(neighbor.fontSize, line.fontSize);
    } else {
      merged.push({ ...line });
    }
  }

  return merged;
}

/** How many separate runs of text the element holds, at any depth. */
function countTextRuns(element: Element, range: Range): number {
  const walker = document.createTreeWalker(element, NodeFilter.SHOW_TEXT);
  const lines: TextLine[] = [];
  let textCount = 0;

  while (walker.nextNode()) {
    const text = walker.currentNode;
    if (!(text instanceof Text) || text.data.trim() === "") {
      continue;
    }
    textCount++;
    const fontSize = text.parentElement
      ? parseFloat(getComputedStyle(text.parentElement).fontSize)
      : 0;
    for (const box of getTextBoxes(text, range)) {
      lines.push({ ...box, fontSize });
    }
  }

  // Without layout there are no boxes to tell runs apart by
  return lines.length > 0 ? mergeTextLines(lines).length : textCount;
}

/** A bar as tall as the type, centered on the line it stands in for. */
function getTextBar(line: TextLine): Box {
  const height = Math.min(line.fontSize * TEXT_BAR_EM, line.bottom - line.top);
  const middle = (line.top + line.bottom) / 2;

  return {
    left: line.left,
    top: middle - height / 2,
    right: line.right,
    bottom: middle + height / 2,
  };
}

const round = (value: number) => Math.round(value * 100) / 100;

/**
 * Works out the skeleton to draw over `sample`: a bar for each run of text, and
 * a block for each image, control, and element with a surface of its own that
 * holds no more than one run of text. Positions are relative to `layer`.
 */
export function measureBones(
  sample: HTMLElement,
  layer: HTMLElement,
): Measurement {
  const origin = layer.getBoundingClientRect();
  // A transform scaling the layer (a modal's entrance, say) scales its rects
  const scaleX = layer.offsetWidth > 0 ? origin.width / layer.offsetWidth : 1;
  const scaleY =
    layer.offsetHeight > 0 ? origin.height / layer.offsetHeight : 1;
  const range = document.createRange();
  const bones: Bone[] = [];
  const lines: TextLine[] = [];
  const covered = new Set<Element>();

  const toBone = (box: Box, radius: string): Bone => ({
    left: round((box.left - origin.left) / scaleX),
    top: round((box.top - origin.top) / scaleY),
    width: round((box.right - box.left) / scaleX),
    height: round((box.bottom - box.top) / scaleY),
    radius,
  });

  const visit = (
    parent: Element,
    parentStyle: CSSStyleDeclaration,
    clip: Box | null,
    backdrop: string,
  ) => {
    for (const node of parent.childNodes) {
      if (node instanceof Text) {
        const fontSize = parseFloat(parentStyle.fontSize);
        for (const textBox of getTextBoxes(node, range)) {
          const box = intersect(textBox, clip);
          if (box) {
            lines.push({ ...box, fontSize });
          }
        }
        continue;
      }
      if (!(node instanceof Element)) {
        continue;
      }

      const hint = node.getAttribute(SKELETON_HINT_ATTRIBUTE);
      if (hint === "keep" || hint === "ignore") {
        continue;
      }
      const style = getComputedStyle(node);
      if (isHidden(style)) {
        continue;
      }

      const isBlock =
        hint === "block" ||
        node.matches(MEDIA_SELECTOR) ||
        (hint !== "frame" &&
          hasSurface(style, backdrop) &&
          countTextRuns(node, range) <= 1);
      const box = intersect(node.getBoundingClientRect(), clip);

      if (isBlock) {
        covered.add(node);
        if (box) {
          const hasOwnRadius = parseFloat(style.borderRadius) > 0;
          bones.push(
            toBone(box, hasOwnRadius ? style.borderRadius : TEXT_RADIUS),
          );
        }
        continue;
      }

      const childBackdrop = isTransparent(style.backgroundColor)
        ? backdrop
        : style.backgroundColor;
      const clipsOverflow =
        style.overflowX !== "visible" || style.overflowY !== "visible";
      if (!clipsOverflow) {
        visit(node, style, clip, childBackdrop);
      } else if (box) {
        visit(node, style, box, childBackdrop);
      }
    }
  };

  visit(sample, getComputedStyle(sample), null, getBackdrop(sample));

  for (const line of mergeTextLines(lines)) {
    bones.push(toBone(getTextBar(line), TEXT_RADIUS));
  }

  return { bones, covered };
}
