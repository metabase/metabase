import { match } from "ts-pattern";
import { t } from "ttag";

import { color } from "metabase/ui/colors";
import type { ColorName } from "metabase/ui/colors/types";
import type { LifecycleState } from "metabase-types/api";

const STATE_COLOR_NAMES: Record<LifecycleState, ColorName> = {
  new: "accent0",
  returning: "accent2",
  resurrected: "accent4",
  dormant: "accent3",
};

export const getLifecycleStateName = (state: LifecycleState): string =>
  match(state)
    .with("new", () => t`New`)
    .with("returning", () => t`Returning`)
    .with("resurrected", () => t`Came back`)
    .with("dormant", () => t`Went quiet`)
    .exhaustive();

/** The key of the state's color in the `display.colors` setting. */
export const getLifecycleStateColorKey = (state: LifecycleState): string =>
  `state.${state}`;

/**
 * The state's picked color, or the palette's. Only the palette's has a name,
 * which keeps it following the active palette.
 */
export const getLifecycleStateColor = (
  state: LifecycleState,
  colors: Partial<Record<string, string>>,
): { color: string; color_name?: string } => {
  const pickedColor = colors[getLifecycleStateColorKey(state)];
  const colorName = STATE_COLOR_NAMES[state];
  return pickedColor !== undefined
    ? { color: pickedColor }
    : { color: color(colorName), color_name: colorName };
};
