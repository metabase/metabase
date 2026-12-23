// Uneven widths keep stacked skeleton lines from looking mechanically uniform.
// They're fixed rather than random so a skeleton doesn't reshuffle on re-render.
const SKELETON_LINE_WIDTHS = [
  "70%",
  "55%",
  "80%",
  "45%",
  "65%",
  "75%",
  "50%",
  "60%",
];

/** A natural-looking width for the line at `index` in a list of lines. */
export function getSkeletonLineWidth(index: number): string {
  return SKELETON_LINE_WIDTHS[index % SKELETON_LINE_WIDTHS.length];
}

const FILLER_UPPERCASE = "X";
const FILLER_LOWERCASE = "x";
const FILLER_DIGIT = "0";

/**
 * Replaces every letter and digit with filler of the same case, so the result
 * takes up about as much room as `text` but holds none of its content. Use it
 * for text a skeleton remembers between visits.
 */
export function toSkeletonFiller(text: string): string {
  return text.replace(/\p{Lu}|\p{L}|\p{N}/gu, (character) => {
    if (/\p{Lu}/u.test(character)) {
      return FILLER_UPPERCASE;
    }
    return /\p{N}/u.test(character) ? FILLER_DIGIT : FILLER_LOWERCASE;
  });
}
