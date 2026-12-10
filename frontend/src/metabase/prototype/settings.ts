import type { PrototypeSetting, SegmentedPrototypeSetting } from "./types";

/**
 * PROTOTYPE: which version of the dashboard editing prototype is shown. Code that differs
 * between versions reads this with `usePrototypeSetting(PROTOTYPE_VERSION)`.
 */
export const PROTOTYPE_VERSION = {
  type: "segmented",
  key: "prototype-version",
  label: "Version",
  description:
    "Version A: the prototype as presented on 9 December. Version B: the same for now; changes from the feedback go here.",
  options: [
    { value: "a", label: "Version A" },
    { value: "b", label: "Version B" },
  ],
  defaultValue: "a",
} as const satisfies SegmentedPrototypeSetting;

/**
 * The settings of the current prototype, in the order the prototype settings
 * submenu shows them. Each prototype branch lists its own settings here and
 * reads them with `usePrototypeSetting`. See PROTOTYPE.md.
 */
export const PROTOTYPE_SETTINGS: readonly PrototypeSetting[] = [
  PROTOTYPE_VERSION,
];
