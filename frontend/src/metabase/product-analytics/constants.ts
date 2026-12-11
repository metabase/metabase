import type { CommonSettings } from "./analyses/types";

/**
 * Settings the URL keeps but a save doesn't. A drill is what the user is
 * looking at, not part of the analysis.
 */
export const UNSAVED_SETTING_KEYS = [
  "drill",
] as const satisfies readonly (keyof CommonSettings)[];

/** Settings that change how the chart looks, not what the analysis runs. */
export const DISPLAY_SETTING_KEYS = [
  "display.settings",
  "display.colors",
] as const satisfies readonly (keyof CommonSettings)[];
