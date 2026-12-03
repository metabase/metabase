import type { PrototypeSetting, SegmentedPrototypeSetting } from "./types";

export const VISUALIZATION_EDITOR_LAYOUT: SegmentedPrototypeSetting = {
  type: "segmented",
  key: "visualization-editor-layout",
  label: "Visualization editor",
  description:
    "Sidebar: the settings are in a panel docked to the right of the dashboard, which gets narrower. More layouts come later.",
  options: [{ value: "sidebar", label: "Sidebar" }],
  defaultValue: "sidebar",
};

/**
 * The settings of the current prototype, in the order the prototype settings
 * submenu shows them. Each prototype branch lists its own settings here and
 * reads them with `usePrototypeSetting`. See PROTOTYPE.md.
 */
export const PROTOTYPE_SETTINGS: readonly PrototypeSetting[] = [
  VISUALIZATION_EDITOR_LAYOUT,
];
