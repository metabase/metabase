import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen } from "__support__/ui";
import { getAggregationItems } from "metabase/query_builder";
import { getFilterItems } from "metabase/querying/filters/components/FilterPanel/utils";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import { DropdownFilterBadgeList } from "./Filter/DropdownFilterBadgeList";
import type { FilterPicker } from "./Filter/FilterPicker";
import { useFilterData } from "./Filter/hooks/use-filter-data";
import { Summarize } from "./Summarize/Summarize";
import type { SummarizePicker } from "./Summarize/SummarizePicker";
import { useSummarizeData } from "./Summarize/use-summarize-data";

jest.mock("./Filter/hooks/use-filter-data");
jest.mock("./Summarize/use-summarize-data");
jest.mock("./Filter/FilterPicker", () => ({
  FilterPicker: ({ filterItem }: Parameters<typeof FilterPicker>[0]) =>
    filterItem && (
      <button onClick={() => filterItem.onUpdateFilter(filterItem.filter)}>
        Apply filter
      </button>
    ),
}));
jest.mock("./Summarize/SummarizePicker", () => ({
  SummarizePicker: ({ aggregation }: Parameters<typeof SummarizePicker>[0]) =>
    aggregation && (
      <button
        onClick={() => aggregation.onUpdateAggregation(aggregation.aggregation)}
      >
        Apply summary
      </button>
    ),
}));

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
      aggregations: [
        { type: "operator", operator: "count" },
        { type: "operator", operator: "count" },
      ],
    },
  ],
});

it("keeps the open filter editor attached to its filter when an earlier duplicate label is removed", async () => {
  const filters = getFilterItems(query).map((item) => ({
    ...item,
    ...Lib.displayInfo(query, item.stageIndex, item.filter),
    name: "order-total",
    displayName: "Order total",
    onRemoveFilter: jest.fn<void, []>(),
    onUpdateFilter: jest.fn<void, [Lib.Filterable]>(),
  }));
  const [, chosen] = filters;
  jest.mocked(useFilterData).mockReturnValue(filters);
  const { rerender } = renderWithProviders(<DropdownFilterBadgeList />);
  await userEvent.click(screen.getAllByText("Order total")[1]);
  expect(screen.getByRole("button", { name: "Apply filter" })).toBeVisible();

  jest.mocked(useFilterData).mockReturnValue([{ ...chosen, filterIndex: 0 }]);
  rerender(<DropdownFilterBadgeList />);
  await userEvent.click(screen.getByRole("button", { name: "Apply filter" }));
  expect(chosen.onUpdateFilter).toHaveBeenCalledWith(chosen.filter);
  expect(filters[0].onUpdateFilter).not.toHaveBeenCalled();
});

it("keeps the open summary editor attached to its aggregation when an earlier duplicate label is removed", async () => {
  const aggregations = getAggregationItems({ query, stageIndex: 0 }).map(
    (item) => ({
      ...item,
      displayName: "Count of rows",
      onRemoveAggregation: jest.fn<void, []>(),
      onUpdateAggregation: jest.fn<void, [Lib.Aggregable]>(),
    }),
  );
  const [, chosen] = aggregations;
  jest.mocked(useSummarizeData).mockReturnValue(aggregations);
  const { rerender } = renderWithProviders(<Summarize />);
  await userEvent.click(screen.getAllByText("Count of rows")[1]);
  expect(screen.getByRole("button", { name: "Apply summary" })).toBeVisible();

  jest
    .mocked(useSummarizeData)
    .mockReturnValue([{ ...chosen, aggregationIndex: 0 }]);
  rerender(<Summarize />);
  await userEvent.click(screen.getByRole("button", { name: "Apply summary" }));
  expect(chosen.onUpdateAggregation).toHaveBeenCalledWith(chosen.aggregation);
  expect(aggregations[0].onUpdateAggregation).not.toHaveBeenCalled();
});
