import type { ColorName } from "metabase/ui/colors/types";

const EDITED_COLORS: Partial<Record<ColorName, ColorName>> = {
  "core-filter": "button-filled-filter-default",
  // no summarize token is darker; this green is the next shade of the summarize color
  "core-summarize": "button-filled-positive-default",
};

/** The color of a clause pill while the step's inline editor edits its clause. */
export function getEditedColor(color: ColorName): ColorName {
  return EDITED_COLORS[color] ?? color;
}
