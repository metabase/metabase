import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen } from "__support__/ui";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import { ClauseStep } from "./ClauseStep";

it("keeps the open editor attached to the filter when filters are reordered", async () => {
  const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [
      {
        source: { type: "table", id: ORDERS_ID },
        filters: [10, 20].map((value) => ({
          type: "operator" as const,
          operator: ">",
          args: [
            { type: "column", name: "TOTAL" },
            { type: "literal", value },
          ],
        })),
      },
    ],
  });
  const [first, second] = Lib.filters(query, 0);
  const filterName = (filter: Lib.FilterClause) =>
    Lib.isSameClause(filter, first) ? "First filter" : "Second filter";
  const renderStep = (items: Lib.FilterClause[]) => (
    <ClauseStep
      color="core-brand"
      items={items}
      renderName={filterName}
      renderPopover={({ item }) =>
        item ? <div>Editing {filterName(item)}</div> : null
      }
      onRemove={() => undefined}
      onReorder={() => undefined}
    />
  );

  const { rerender } = renderWithProviders(renderStep([first, second]));
  await userEvent.click(screen.getByText("Second filter"));
  expect(screen.getByText("Editing Second filter")).toBeVisible();

  rerender(renderStep([second, first]));
  expect(screen.getByText("Editing Second filter")).toBeVisible();
  expect(screen.queryByText("Editing First filter")).not.toBeInTheDocument();
});
