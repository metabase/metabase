import type { PrototypeSetting, SegmentedPrototypeSetting } from "./types";

export const VISUALIZATION_EDITOR_LAYOUT: SegmentedPrototypeSetting = {
  type: "segmented",
  key: "visualization-editor-layout",
  label: "Visualization editor",
  description:
    "Sidebar: a click on a card opens its settings in a panel docked to the right of the dashboard. Questions from the Add questions list can be dragged onto the dashboard or a card. Card builder: Roman's prototype. Editing has Build, Style and Preview modes; a card's series are built from tables, metrics and questions in a side panel, and the add buttons are in a toolbar at the bottom. Notebook: the card builder, with each series and grouping in a card whose header picks how it's summarized or grouped.",
  options: [
    { value: "sidebar", label: "Sidebar" },
    { value: "card-builder", label: "Card builder" },
    { value: "notebook", label: "Notebook" },
  ],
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
