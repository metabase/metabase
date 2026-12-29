import userEvent from "@testing-library/user-event";
import { useState } from "react";

import {
  editPill,
  focusBar,
  getPillTexts,
  typeText,
} from "__support__/filter-bar";
import { createMockMetadata } from "__support__/metadata";
import {
  setupDatabaseEndpoints,
  setupUserMetabotPermissionsEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  act,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type { CardDisplayType } from "metabase-types/api";
import { createMockUserMetabotPermissions } from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  PRODUCTS,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { QuestionFilterBarHeader } from "./QuestionFilterBarHeader";

const metadata = createMockMetadata({
  databases: [createSampleDatabase()],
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

const TEST_AGGREGATED_QUERY = Lib.createTestQuery(SAMPLE_PROVIDER, {
  stages: [
    {
      source: { type: "table", id: ORDERS_ID },
      aggregations: [{ type: "operator", operator: "count" }],
      breakouts: [
        {
          type: "column",
          sourceFieldId: ORDERS.PRODUCT_ID,
          fieldId: PRODUCTS.CATEGORY,
        },
      ],
    },
  ],
});

type SetupOpts = {
  isExpanded?: boolean;
  initialQuery?: Lib.Query;
  display?: CardDisplayType;
  hasAi?: boolean;
};

const setup = async ({
  isExpanded = true,
  initialQuery = TEST_MULTISTAGE_QUERY,
  display = "table",
  hasAi = false,
}: SetupOpts = {}) => {
  const onChange = jest.fn<void, [Lib.Query]>();

  setupDatabaseEndpoints(createSampleDatabase());
  setupUserMetabotPermissionsEndpoint(
    createMockUserMetabotPermissions({ "metabot-nlq": hasAi ? "yes" : "no" }),
  );

  const WrappedFilterHeader = () => {
    const [query, setQuery] = useState(initialQuery);

    const question = Question.create({
      metadata,
      display,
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

  renderWithProviders(<WrappedFilterHeader />, {
    storeInitialState: createMockState({
      settings: mockSettings({ "llm-mini-model-configured?": hasAi }),
    }),
  });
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

  it("should edit a filter of a later stage as a formula", async () => {
    const { getNextQuery } = await setup();

    const countPill = screen.getAllByTestId("filter-pill")[1];
    await userEvent.click(within(countPill).getByText("Count"));
    await userEvent.click(await screen.findByText("Custom expression"));
    const input = await screen.findByTestId("custom-expression-query-editor");
    await waitFor(() => expect(input).toHaveTextContent("[Count] > 5"));
    await userEvent.clear(input);
    await userEvent.type(input, "[[Count] > 50");
    await userEvent.click(screen.getByRole("button", { name: "Done" }));

    await waitFor(() =>
      expect(getFilterNames(getNextQuery())).toEqual([
        ["Quantity is greater than 4"],
        ["Count is greater than 50"],
        ["User → Source is Organic"],
      ]),
    );
  });

  it("should offer Ask AI for a new formula", async () => {
    await setup({ hasAi: true });

    await focusBar();
    await userEvent.click(screen.getByText("Custom expression"));

    expect(
      await screen.findByRole("textbox", { name: "Prompt for AI" }),
    ).toBeInTheDocument();
  });

  it("should not offer the summaries for a pivot table", async () => {
    await setup({ initialQuery: TEST_AGGREGATED_QUERY, display: "pivot" });

    await focusBar();

    expect(screen.getByText("Orders")).toBeInTheDocument();
    expect(screen.queryByText("Summaries")).not.toBeInTheDocument();
  });

  it("should offer the summaries for other displays", async () => {
    await setup({ initialQuery: TEST_AGGREGATED_QUERY, display: "table" });

    await focusBar();

    expect(screen.getByText("Summaries")).toBeInTheDocument();
  });
});
