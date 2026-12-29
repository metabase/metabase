import { renderWithProviders, screen, within } from "__support__/ui";
import { getRequiredFilterState } from "metabase/querying/required-filter";
import { createNewRequiredFilterQuestion } from "metabase/querying/required-filter/test-utils";
import type { Table } from "metabase-types/api";

import { FilterPanel } from "./FilterPanel";

type SetupOpts = {
  ordersOpts?: Partial<Table>;
};

function setup({ ordersOpts }: SetupOpts = {}) {
  const { question } = createNewRequiredFilterQuestion(ordersOpts);

  renderWithProviders(
    <FilterPanel
      query={question.query()}
      requiredFilter={getRequiredFilterState(question, null)}
      onChange={jest.fn()}
    />,
  );
}

function getPill(name: string) {
  return screen
    .getAllByTestId("filter-pill")
    .find((pill) => within(pill).queryByText(name) != null);
}

describe("FilterPanel", () => {
  it("shows the required filter with no remove control, and the segment with one", () => {
    setup();
    const requiredPill = getPill("Created At is in the previous 30 days");
    const segmentPill = getPill("Big orders");
    expect(requiredPill).toBeDefined();
    expect(
      requiredPill && within(requiredPill).queryByLabelText("Remove"),
    ).toBeNull();
    expect(
      segmentPill && within(segmentPill).getByLabelText("Remove"),
    ).toBeInTheDocument();
  });
});
