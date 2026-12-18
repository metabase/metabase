import type { PrototypeSetting, SegmentedPrototypeSetting } from "./types";

/**
 * PROTOTYPE: which version of the dashboard editing prototype is shown. Code that differs
 * between versions reads this with `usePrototypeSetting(PROTOTYPE_VERSION)`.
 */
export const PROTOTYPE_VERSION: SegmentedPrototypeSetting = {
  type: "segmented",
  key: "prototype-version",
  label: "Version",
  description:
    'Version A: the prototype as presented on 9 December. Version B: changes from the feedback. Version C: Version B, as the base for the version that goes to handoff. Version D: Version C, with the changes from the next round of feedback. Card filters: Version B with the card\'s filters in its panel, and a compact panel where each part shows only once it has something, with colored "+" buttons to add them. Filters tab: Version B with the card\'s filters in a "Filters" tab of its panel. Drop confirmation: Version B, where dropping something from the "Add" panel on a card first asks what the merged card is grouped by.',
  options: [
    { value: "a", label: "Version A" },
    { value: "b", label: "Version B" },
    // "c" was taken by "Card filters" when this version was added
    { value: "vc", label: "Version C" },
    // "d" was taken by "Filters tab"
    { value: "vd", label: "Version D" },
    { value: "c", label: "Card filters" },
    { value: "d", label: "Filters tab" },
    { value: "e", label: "Drop confirmation" },
  ],
  defaultValue: "a",
};

/**
 * PROTOTYPE: whether a version has what Version C introduced. Version D starts as a copy of
 * Version C, so what only Version D has is checked with `version === "vd"`.
 */
export function isVersionCOrLater(version: string) {
  return version === "vc" || version === "vd";
}

/**
 * The settings of the current prototype, in the order the prototype settings
 * submenu shows them. Each prototype branch lists its own settings here and
 * reads them with `usePrototypeSetting`. See PROTOTYPE.md.
 */
/** Version C: how large every new card that shows data starts, in grid columns and rows. */
export const NEW_CARD_SIZE = { width: 8, height: 6 };

export const PROTOTYPE_SETTINGS: readonly PrototypeSetting[] = [
  PROTOTYPE_VERSION,
];
