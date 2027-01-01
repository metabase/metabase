export const SKELETON_HINT_ATTRIBUTE = "data-skeleton";

/**
 * Spread one onto an element inside a `MeasuredSkeleton` sample to say how the
 * skeleton draws it, where the default isn't right.
 */
export const SKELETON_HINTS = {
  /** Shown as it is, with whatever it holds, rather than measured. */
  keep: { [SKELETON_HINT_ATTRIBUTE]: "keep" },
  /** Drawn as one block, whatever it holds. */
  block: { [SKELETON_HINT_ATTRIBUTE]: "block" },
  /** Keeps its own background and border, with what it holds drawn inside. */
  frame: { [SKELETON_HINT_ATTRIBUTE]: "frame" },
  /** Not drawn at all. */
  ignore: { [SKELETON_HINT_ATTRIBUTE]: "ignore" },
} as const;
