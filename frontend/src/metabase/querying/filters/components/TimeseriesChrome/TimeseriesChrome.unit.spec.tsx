import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen } from "__support__/ui";
import {
  type RequiredFilterState,
  getRequiredFilterState,
} from "metabase/querying/required-filter";
import { createNewRequiredFilterQuestion } from "metabase/querying/required-filter/test-utils";
import * as Lib from "metabase-lib";
import {
  DEFAULT_TEST_QUERY,
  SAMPLE_METADATA,
  SAMPLE_PROVIDER,
} from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type { TestBreakoutSpec } from "metabase-types/api";
import { createMockCard } from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  PRODUCTS_ID,
} from "metabase-types/api/mocks/presets";

import { TimeseriesChrome } from "./TimeseriesChrome";

interface SetupOpts {
  query?: Lib.Query;
  question?: Question;
  requiredFilter?: RequiredFilterState;
}

function setup({
  query = Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
  question = new Question(createMockCard(), SAMPLE_METADATA).setQuery(query),
  requiredFilter,
}: SetupOpts = {}) {
  const stageIndex = -1;
  const updateQuestion = jest.fn<void, [Question, { run?: boolean }?]>();

  const getNextBreakouts = () => {
    const nextQuestion = updateQuestion.mock.calls[0][0];
    const nextQuery = nextQuestion.query();
    return Lib.breakouts(nextQuery, stageIndex).map((breakout) =>
      Lib.displayInfo(nextQuery, stageIndex, breakout),
    );
  };

  const getNextFilterNames = () => {
    const nextQuestion = updateQuestion.mock.calls[0][0];
    const nextQuery = nextQuestion.query();
    return Lib.filters(nextQuery, stageIndex).map(
      (filter) => Lib.displayInfo(nextQuery, stageIndex, filter).displayName,
    );
  };

  renderWithProviders(
    <TimeseriesChrome
      question={question}
      updateQuestion={updateQuestion}
      requiredFilter={requiredFilter}
    />,
  );

  return { updateQuestion, getNextBreakouts, getNextFilterNames };
}

/** A new question on Orders with its required filter, counted by Created At: Month. */
function createRequiredFilterTimeseriesQuestion() {
  const { question } = createNewRequiredFilterQuestion();
  const query = Lib.aggregateByCount(question.query(), 0);
  const createdAt = Lib.breakoutableColumns(query, 0).find(
    (column) => Lib.displayInfo(query, 0, column).name === "CREATED_AT",
  );
  if (createdAt == null) {
    throw new Error("Created At is not breakoutable");
  }
  const month = Lib.availableTemporalBuckets(query, 0, createdAt).find(
    (bucket) => Lib.displayInfo(query, 0, bucket).shortName === "month",
  );
  return question.setQuery(
    Lib.breakout(query, 0, Lib.withTemporalBucket(createdAt, month ?? null)),
  );
}

async function clearDateFilter(from: string) {
  await userEvent.click(screen.getByTestId("timeseries-filter-button"));
  await userEvent.click(await screen.findByDisplayValue(from));
  await userEvent.click(screen.getByRole("option", { name: "All time" }));
  await userEvent.click(screen.getByRole("button", { name: "Apply" }));
}

describe("TimeseriesChrome", () => {
  it("should not render the chrome if there are no breakouts", () => {
    setup();
    expect(screen.queryByText("View")).not.toBeInTheDocument();
  });

  it("should not render the chrome if there are no breakouts on a temporal column", () => {
    const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: {
            type: "table",
            id: ORDERS_ID,
          },
          breakouts: [
            {
              type: "column",
              name: "CATEGORY",
              sourceFieldId: ORDERS.PRODUCT_ID,
            },
          ],
        },
      ],
    });
    setup({ query });
    expect(screen.queryByText("View")).not.toBeInTheDocument();
  });

  it.each<{ title: string; breakouts: TestBreakoutSpec[] }>([
    {
      title: "before",
      breakouts: [
        { type: "column", name: "Custom column" },
        { type: "column", name: "CREATED_AT", unit: "month" },
      ],
    },
    {
      title: "after",
      breakouts: [
        { type: "column", name: "CREATED_AT", unit: "month" },
        { type: "column", name: "Custom column" },
      ],
    },
  ])(
    "should render the chrome with a custom column breakout $title the temporal one (metabase#34688, metabase#34690)",
    ({ breakouts }) => {
      const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
        stages: [
          {
            source: { type: "table", id: PRODUCTS_ID },
            expressions: [
              {
                name: "Custom column",
                value: {
                  type: "operator",
                  operator: "concat",
                  args: [
                    { type: "column", name: "TITLE" },
                    { type: "literal", value: "!" },
                  ],
                },
              },
            ],
            aggregations: [{ type: "operator", operator: "count", args: [] }],
            breakouts,
          },
        ],
      });
      setup({ query });

      expect(
        screen.getByTestId("timeseries-filter-button"),
      ).toBeInTheDocument();
      expect(screen.getByTestId("timeseries-bucket-button")).toHaveTextContent(
        "Month",
      );
    },
  );

  it("should allow to change the temporal unit for a breakout", async () => {
    const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: {
            type: "table",
            id: ORDERS_ID,
          },
          breakouts: [
            {
              type: "column",
              name: "CREATED_AT",
              unit: "month",
            },
          ],
        },
      ],
    });
    const { getNextBreakouts } = setup({ query });

    await userEvent.click(screen.getByText("Month"));
    await userEvent.click(await screen.findByText("Year"));

    expect(getNextBreakouts()).toMatchObject([
      { displayName: "Created At: Year" },
    ]);
  });

  it("should allow to change the temporal unit for a breakout when there are multiple breakouts of the same column", async () => {
    const query = Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: {
            type: "table",
            id: ORDERS_ID,
          },
          breakouts: [
            {
              type: "column",
              name: "CREATED_AT",
              unit: "month",
            },
            {
              type: "column",
              name: "CREATED_AT",
              unit: "year",
            },
          ],
        },
      ],
    });
    const { getNextBreakouts } = setup({ query });

    await userEvent.click(screen.getByText("Month"));
    await userEvent.click(await screen.findByText("Quarter"));

    expect(getNextBreakouts()).toMatchObject([
      { displayName: "Created At: Quarter" },
      { displayName: "Created At: Year" },
    ]);
  });
  it("should not offer All time when the filter is a locked required filter", async () => {
    const question = createRequiredFilterTimeseriesQuestion();
    setup({
      question,
      requiredFilter: getRequiredFilterState(question, null),
    });

    await userEvent.click(screen.getByTestId("timeseries-filter-button"));
    await userEvent.click(await screen.findByDisplayValue("Previous"));

    expect(
      screen.queryByRole("option", { name: "All time" }),
    ).not.toBeInTheDocument();
  });

  it("should remove the date filter when All time is picked where the rule is not applied", async () => {
    const { getNextFilterNames } = setup({
      question: createRequiredFilterTimeseriesQuestion(),
    });

    await clearDateFilter("Previous");

    expect(getNextFilterNames()).toEqual(["Big orders"]);
  });
});
