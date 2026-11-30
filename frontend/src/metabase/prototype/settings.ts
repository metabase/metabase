import type {
  BooleanPrototypeSetting,
  PrototypeSetting,
  SegmentedPrototypeSetting,
} from "./types";

export const VISUALIZATION_EDITOR_LAYOUT: SegmentedPrototypeSetting = {
  type: "segmented",
  key: "visualization-editor-layout",
  label: "Visualization editor",
  description:
    "Modal: a full-size modal. Floating: the dashboard card moves to the center of the screen, with the settings in a card next to it. Inspector: the dashboard stays in place, and the settings are in a small floating panel that can be dragged. Sidebar: the settings are in a panel docked to the right of the dashboard, which gets narrower. Direct manipulation: a click on a card opens a small popover with a few options; its buttons open the sidebar.",
  options: [
    { value: "modal", label: "Modal" },
    { value: "floating", label: "Floating" },
    { value: "inspector", label: "Inspector" },
    { value: "sidebar", label: "Sidebar" },
    { value: "direct", label: "Direct manipulation" },
  ],
  defaultValue: "modal",
};

export const CLICK_TO_EDIT_CARDS: BooleanPrototypeSetting = {
  type: "boolean",
  key: "click-to-edit-cards",
  label: "Click a card to edit it",
  description:
    "On: in dashboard edit mode, a click on a card opens the visualization editor and gives the card a blue border. Cards have no toolbar on hover, the cursor stays the default arrow, and the page has no grid in the background. Off: the current behavior, with the editor opened from the card's toolbar.",
  defaultValue: true,
};

/**
 * The settings of the current prototype, in the order the prototype settings
 * submenu shows them. Each prototype branch lists its own settings here and
 * reads them with `usePrototypeSetting`. See PROTOTYPE.md.
 */
export const PROTOTYPE_SETTINGS: readonly PrototypeSetting[] = [
  VISUALIZATION_EDITOR_LAYOUT,
  CLICK_TO_EDIT_CARDS,
];
