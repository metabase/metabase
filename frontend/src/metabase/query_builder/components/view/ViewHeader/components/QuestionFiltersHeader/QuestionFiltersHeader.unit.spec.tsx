import userEvent from "@testing-library/user-event";
import { useState } from "react";

import { createMockMetadata } from "__support__/metadata";
import {
  setupDatabaseEndpoints,
  setupFieldValuesEndpoint,
  setupUserMetabotPermissionsEndpoint,
} from "__support__/server-mocks";
import { renderWithProviders, screen, within } from "__support__/ui";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type { GetFieldValuesResponse } from "metabase-types/api";
import {
  ORDERS,
  ORDERS_ID,
  PEOPLE_SOURCE_VALUES,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { QuestionFiltersHeader } from "./QuestionFiltersHeader";

const metadata = createMockMetadata({
  databases: [createSampleDatabase()],
});

type SetupOpts = {
  query?: Lib.Query;
  fieldValues?: GetFieldValuesResponse;
  isExpanded?: boolean;
};

type DateFilterCase = {
  unit: "week" | "month" | "year";
  values: [string, string];
  filterName: string;
};

function setup({
  query: initialQuery = TEST_MULTISTAGE_QUERY,
  fieldValues,
  isExpanded = true,
}: SetupOpts = {}) {
  const onChange = jest.fn();

  setupDatabaseEndpoints(createSampleDatabase());
  setupUserMetabotPermissionsEndpoint();

  if (fieldValues) {
    setupFieldValuesEndpoint(fieldValues);
  }

  function WrappedFilterHeader() {
    const [query, setQuery] = useState(initialQuery);

    const question = Question.create({
      metadata,
      dataset_query: Lib.toJsQuery(query),
    });

    const handleQueryChange = (question: Question) => {
      const nextQuery = question.query();
      setQuery(nextQuery);
      onChange(nextQuery);
    };

    return (
      <div data-testid="TEST_CONTAINER">
        <QuestionFiltersHeader
          question={question}
          expanded={isExpanded}
          updateQuestion={handleQueryChange}
        />
      </div>
    );
  }

  renderWithProviders(<WrappedFilterHeader />);

  function getNextQuery() {
    const [nextQuery] = onChange.mock.lastCall;
    return nextQuery;
  }

  function getFilterColumnNameForStage(stageIndex: number) {
    const query = getNextQuery();
    const [filter] = Lib.filters(query, stageIndex);
    const parts = Lib.filterParts(query, stageIndex, filter);
    const column = checkNotNull(parts?.column);
    return Lib.displayInfo(query, stageIndex, column).longDisplayName;
  }

  return { getNextQuery, getFilterColumnNameForStage };
}

describe("QuestionFiltersHeader", () => {
  it("should not render if expanded is false", () => {
    setup({ isExpanded: false });
    expect(screen.queryByTestId("TEST_CONTAINER")).toBeEmptyDOMElement();
  });

  it("should render filters from all stages", () => {
    setup();
    expect(screen.getAllByTestId("filter-pill")).toHaveLength(3);
    expect(screen.getByText("Quantity is greater than 4")).toBeInTheDocument();
    expect(screen.getByText("Count is greater than 5")).toBeInTheDocument();
    expect(screen.getByText("User → Source is Organic")).toBeInTheDocument();
  });

  it.each<DateFilterCase>([
    {
      unit: "month",
      values: ["2025-04-01", "2025-04-30"],
      filterName: "Created At: Month is Apr 1–30, 2025",
    },
    {
      unit: "week",
      values: ["2025-07-13", "2025-07-19"],
      filterName: "Created At: Week is Jul 13–19, 2025",
    },
    {
      unit: "year",
      values: ["2025-01-01", "2025-12-31"],
      filterName: "Created At: Year is Jan 1 – Dec 31, 2025",
    },
    {
      unit: "month",
      values: ["2025-09-01T00:00:00", "2026-02-01T00:00:00"],
      filterName:
        "Created At: Month is Sep 1, 2025, 12:00 AM – Feb 1, 2026, 12:00 AM",
    },
  ])(
    "should render $filterName",
    ({ unit, values: [start, end], filterName }) => {
      setup({
        query: Lib.createTestQuery(SAMPLE_PROVIDER, {
          stages: [
            {
              source: { type: "table", id: ORDERS_ID },
              aggregations: [{ type: "operator", operator: "count" }],
              breakouts: [{ type: "column", name: "CREATED_AT", unit }],
            },
            {
              filters: [
                {
                  type: "operator",
                  operator: "between",
                  args: [
                    { type: "column", name: "CREATED_AT" },
                    { type: "literal", value: start },
                    { type: "literal", value: end },
                  ],
                },
              ],
            },
          ],
        }),
      });
      expect(screen.getByText(filterName)).toBeInTheDocument();
    },
  );

  it.each([
    { columnName: "ID", filterName: "ID is 1" },
    { columnName: "PRODUCT_ID", filterName: "Product ID is 1" },
  ])("should render $filterName", ({ columnName, filterName }) => {
    setup({
      query: Lib.createTestQuery(SAMPLE_PROVIDER, {
        stages: [
          {
            source: { type: "table", id: ORDERS_ID },
            filters: [
              {
                type: "operator",
                operator: "=",
                args: [
                  { type: "column", name: columnName },
                  { type: "literal", value: 1 },
                ],
              },
            ],
          },
        ],
      }),
    });
    expect(screen.getByText(filterName)).toBeInTheDocument();
  });

  it("should update a filter on the last stage", async () => {
    const { getNextQuery, getFilterColumnNameForStage } = setup({
      fieldValues: PEOPLE_SOURCE_VALUES,
    });

    await userEvent.click(screen.getByText("User → Source is Organic"));
    await userEvent.click(await screen.findByLabelText("Filter operator"));
    await userEvent.click(await screen.findByText("Is empty"));
    await userEvent.click(screen.getByText("Update filter"));

    expect(screen.getByText("User → Source is empty")).toBeInTheDocument();
    expect(
      screen.queryByText("User → Source is Organic"),
    ).not.toBeInTheDocument();
    expect(screen.getByText("Count is greater than 5")).toBeInTheDocument();

    const query = getNextQuery();
    expect(Lib.filters(query, 0)).toHaveLength(1);
    expect(Lib.filters(query, 1)).toHaveLength(1);
    expect(Lib.filters(query, 2)).toHaveLength(1);

    const [nextFilter] = Lib.filters(query, 2);
    const nextFilterParts = Lib.stringFilterParts(query, 2, nextFilter);
    const nextColumnName = getFilterColumnNameForStage(2);
    expect(nextFilterParts).toMatchObject({
      operator: "is-empty",
      column: expect.anything(),
      values: [],
      options: {},
    });
    expect(nextColumnName).toBe("User → Source");
  });

  it("should update a filter on the previous stage", async () => {
    const { getNextQuery, getFilterColumnNameForStage } = setup();

    await userEvent.click(screen.getByText("Count is greater than 5"));
    await userEvent.type(
      await screen.findByDisplayValue("5"),
      "{backspace}110",
    );
    await userEvent.click(screen.getByText("Update filter"));

    expect(screen.getByText("Count is greater than 110")).toBeInTheDocument();
    expect(
      screen.queryByText("Count is greater than 5"),
    ).not.toBeInTheDocument();
    expect(screen.getByText("User → Source is Organic")).toBeInTheDocument();

    const query = getNextQuery();
    expect(Lib.filters(query, 0)).toHaveLength(1);
    expect(Lib.filters(query, 1)).toHaveLength(1);
    expect(Lib.filters(query, 2)).toHaveLength(1);

    const [nextFilter] = Lib.filters(query, 1);
    const nextFilterParts = Lib.numberFilterParts(query, 1, nextFilter);
    const nextColumnName = getFilterColumnNameForStage(1);
    expect(nextFilterParts).toMatchObject({
      operator: ">",
      column: expect.anything(),
      values: [110],
    });
    expect(nextColumnName).toBe("Count");
  });

  it("should remove a filter from the last stage", async () => {
    const { getNextQuery } = setup();

    await userEvent.click(
      within(screen.getByText("User → Source is Organic")).getByLabelText(
        "Remove",
      ),
    );

    expect(
      screen.queryByText("User → Source is Organic"),
    ).not.toBeInTheDocument();
    expect(screen.getByText("Count is greater than 5")).toBeInTheDocument();

    const query = getNextQuery();
    expect(Lib.stageCount(query)).toBe(2);
    expect(Lib.filters(query, 0)).toHaveLength(1);
    expect(Lib.filters(query, 1)).toHaveLength(1);
  });

  it("should hide the filter panel after removing all filters", async () => {
    const { getNextQuery } = setup();
    const removeFilter = (filterName: string) =>
      userEvent.click(
        within(screen.getByText(filterName)).getByLabelText("Remove"),
      );

    await removeFilter("Quantity is greater than 4");
    expect(screen.getByTestId("qb-filters-panel")).toBeInTheDocument();

    await removeFilter("Count is greater than 5");
    expect(screen.getByTestId("qb-filters-panel")).toBeInTheDocument();

    await removeFilter("User → Source is Organic");
    expect(screen.queryByTestId("qb-filters-panel")).not.toBeInTheDocument();
    const query = getNextQuery();
    expect(
      Lib.stageIndexes(query).flatMap((stageIndex) =>
        Lib.filters(query, stageIndex),
      ),
    ).toHaveLength(0);
  });

  it("should remove a filter from the previous stage", async () => {
    const { getNextQuery } = setup();

    await userEvent.click(
      within(screen.getByText("Count is greater than 5")).getByLabelText(
        "Remove",
      ),
    );

    expect(
      screen.queryByText("Count is greater than 5"),
    ).not.toBeInTheDocument();
    expect(screen.getByText("User → Source is Organic")).toBeInTheDocument();

    const query = getNextQuery();
    expect(Lib.filters(query, 0)).toHaveLength(1);
    expect(Lib.filters(query, 1)).toHaveLength(0);
    expect(Lib.filters(query, 2)).toHaveLength(1);
  });
});

/**
 * Stage 0: Count of Orders by User.Source, filtered by Orders.Quantity > 4
 * Stage 1: Count by User.Source, filtered by Count > 5
 * Stage 2: Count by user.Source, filtered by User.Source = "Organic"
 */
const TEST_MULTISTAGE_QUERY = Lib.createTestQuery(SAMPLE_PROVIDER, {
  stages: [
    {
      source: { type: "table", id: ORDERS_ID },
      aggregations: [{ type: "operator", operator: "count" }],
      filters: [
        {
          type: "operator",
          operator: ">",
          args: [
            { type: "column", name: "QUANTITY" },
            { type: "literal", value: 4 },
          ],
        },
      ],
      breakouts: [
        { type: "column", sourceFieldId: ORDERS.USER_ID, name: "SOURCE" },
      ],
    },
    {
      breakouts: [{ type: "column", name: "SOURCE" }],
      filters: [
        {
          type: "operator",
          operator: ">",
          args: [
            { type: "column", name: "count" },
            { type: "literal", value: 5 },
          ],
        },
      ],
    },
    {
      filters: [
        {
          type: "operator",
          operator: "=",
          args: [
            { type: "column", name: "SOURCE" },
            { type: "literal", value: "Organic" },
          ],
        },
      ],
    },
  ],
});
