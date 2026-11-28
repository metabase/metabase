import userEvent from "@testing-library/user-event";
import { useState } from "react";

import { editPill, getPillTexts, typeText } from "__support__/filter-bar";
import { createMockMetadata } from "__support__/metadata";
import { setupDatabaseEndpoints } from "__support__/server-mocks";
import { act, renderWithProviders, screen } from "__support__/ui";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import {
  ORDERS,
  ORDERS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { QuestionFilterBarHeader } from "./QuestionFilterBarHeader";

const metadata = createMockMetadata({
  databases: [createSampleDatabase()],
});

type SetupOpts = {
  isExpanded?: boolean;
};

const setup = async ({ isExpanded = true }: SetupOpts = {}) => {
  const onChange = jest.fn<void, [Lib.Query]>();

  setupDatabaseEndpoints(createSampleDatabase());

  const WrappedFilterHeader = () => {
    const [query, setQuery] = useState(TEST_MULTISTAGE_QUERY);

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
        <QuestionFilterBarHeader
          question={question}
          expanded={isExpanded}
          updateQuestion={handleQueryChange}
        />
      </div>
    );
  };

  renderWithProviders(<WrappedFilterHeader />);
  await act(() => Promise.resolve());

  const getNextQuery = () => checkNotNull(onChange.mock.lastCall)[0];

  return { getNextQuery };
};

const getFilterNames = (query: Lib.Query) =>
  Lib.stageIndexes(query).map((stageIndex) =>
    Lib.filters(query, stageIndex).map(
      (filter) => Lib.displayInfo(query, stageIndex, filter).displayName,
    ),
  );

const removePill = (index: number) =>
  userEvent.click(screen.getAllByLabelText("Remove filter")[index]);

describe("QuestionFilterBarHeader", () => {
  it("should not render if expanded is false", async () => {
    await setup({ isExpanded: false });
    expect(screen.queryByTestId("TEST_CONTAINER")).toBeEmptyDOMElement();
  });

  it("should render filters from all stages", async () => {
    await setup();
    expect(getPillTexts()).toEqual([
      expect.stringContaining("Quantity"),
      expect.stringContaining("Count"),
      expect.stringContaining("Source"),
    ]);
  });

  it("should update a filter on the last stage", async () => {
    const { getNextQuery } = await setup();

    await editPill(2);
    await typeText("Affiliate");
    await userEvent.keyboard("{Enter}");

    expect(getFilterNames(getNextQuery())).toEqual([
      ["Quantity is greater than 4"],
      ["Count is greater than 5"],
      ["User → Source is 2 selections"],
    ]);
  });

  it("should update a filter on the previous stage", async () => {
    const { getNextQuery } = await setup();

    await editPill(1);
    await typeText("0");
    await userEvent.keyboard("{Enter}");

    expect(getFilterNames(getNextQuery())).toEqual([
      ["Quantity is greater than 4"],
      ["Count is greater than 50"],
      ["User → Source is Organic"],
    ]);
  });

  it("should remove a filter from the last stage", async () => {
    const { getNextQuery } = await setup();

    await removePill(2);

    expect(getPillTexts()).toHaveLength(2);
    const query = getNextQuery();
    expect(Lib.stageCount(query)).toBe(2);
    expect(getFilterNames(query)).toEqual([
      ["Quantity is greater than 4"],
      ["Count is greater than 5"],
    ]);
  });

  it("should keep the filter panel after removing all filters", async () => {
    const { getNextQuery } = await setup();

    await removePill(0);
    await removePill(0);
    await removePill(0);

    expect(getPillTexts()).toEqual([]);
    expect(screen.getByTestId("qb-filters-panel")).toBeInTheDocument();
    expect(getFilterNames(getNextQuery()).flat()).toEqual([]);
  });

  it("should remove a filter from the previous stage", async () => {
    const { getNextQuery } = await setup();

    await removePill(1);

    expect(getFilterNames(getNextQuery())).toEqual([
      ["Quantity is greater than 4"],
      [],
      ["User → Source is Organic"],
    ]);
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
