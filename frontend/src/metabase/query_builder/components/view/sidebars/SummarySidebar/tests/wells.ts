import { screen, within } from "__support__/ui";

import type { SummaryWellId } from "../types";

export function getChipLabels(wellId: SummaryWellId) {
  return within(screen.getByTestId(`summary-well-${wellId}`))
    .queryAllByTestId("summary-well-item")
    .map((chip) => chip.textContent);
}
