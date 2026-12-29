import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen } from "__support__/ui";
import type * as Lib from "metabase-lib";
import * as LibMetric from "metabase-lib/metric";
import {
  createMetricMetadata,
  setupDefinition,
} from "metabase-lib/v1/metric/test-helpers";
import {
  createMockMetricDimension,
  createMockNormalizedMetric,
} from "metabase-types/api/mocks/metric";

import { StringFilterPicker } from "./StringFilterPicker";

const METRIC = createMockNormalizedMetric({
  dimensions: [
    createMockMetricDimension({
      display_name: "Category",
      effective_type: "type/Text",
      semantic_type: "type/Category",
    }),
  ],
});

interface SetupOpts {
  operator: Lib.StringFilterOperator;
  values: string[];
}

function setup({ operator, values }: SetupOpts) {
  const definition = setupDefinition(createMetricMetadata([METRIC]), METRIC.id);
  const [dimension] = LibMetric.filterableDimensions(definition);
  const onSelect = jest.fn<void, [LibMetric.FilterClause]>();

  renderWithProviders(
    <StringFilterPicker
      definition={definition}
      dimension={dimension}
      filter={LibMetric.stringFilterClause({
        operator,
        dimension,
        values,
        options: {},
      })}
      onSelect={onSelect}
    />,
  );

  const getNextFilterParts = () => {
    const [filter] = onSelect.mock.lastCall ?? [];
    return filter ? LibMetric.stringFilterParts(definition, filter) : null;
  };

  return { getNextFilterParts };
}

async function setOperator(operator: string) {
  await userEvent.click(screen.getByLabelText("Filter operator"));
  await userEvent.click(
    await screen.findByRole("menuitem", { name: operator }),
  );
}

describe("StringFilterPicker", () => {
  it("should change an existing 'is' filter to a case-insensitive 'contains' filter", async () => {
    const { getNextFilterParts } = setup({
      operator: "=",
      values: ["Gadget"],
    });

    await setOperator("Contains");
    expect(screen.getByLabelText("Case sensitive")).not.toBeChecked();

    await userEvent.click(
      screen.getByRole("button", { name: "Update filter" }),
    );
    expect(getNextFilterParts()).toMatchObject({
      operator: "contains",
      values: ["Gadget"],
      options: { caseSensitive: false },
    });
  });
});
