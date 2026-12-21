import { match } from "ts-pattern";
import { t } from "ttag";

import type { MetabaseAccentColorKey } from "metabase/ui/colors/types";
import type { AnalysisDisplayInfo } from "metabase-lib/analysis";
import type { LifecycleState } from "metabase-types/api";

const STATE_COLOR_NAMES: Record<LifecycleState, MetabaseAccentColorKey> = {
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

/** The palette color picked for the state, or its default. */
export const getLifecycleStateColorName = (
  state: LifecycleState,
  colors: AnalysisDisplayInfo["display.colors"],
): MetabaseAccentColorKey =>
  colors[getLifecycleStateColorKey(state)] ?? STATE_COLOR_NAMES[state];
