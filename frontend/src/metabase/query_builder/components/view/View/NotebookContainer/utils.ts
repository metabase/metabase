export type SidePanelPlacement = "docked" | "overlay";

const MIN_DOCKED_SIDE_PANEL_WIDTH = 300;

/**
 * The side panel docks next to the notebook only when the notebook keeps its minimum width and
 * the panel still gets a usable width. Otherwise it overlays the notebook and the preview.
 */
export function getSidePanelPlacement({
  containerWidth,
  previewWidth,
  minNotebookWidth,
}: {
  containerWidth: number;
  previewWidth: number;
  minNotebookWidth: number;
}): SidePanelPlacement {
  const panelWidth = containerWidth - previewWidth - minNotebookWidth;
  return panelWidth >= MIN_DOCKED_SIDE_PANEL_WIDTH ? "docked" : "overlay";
}
