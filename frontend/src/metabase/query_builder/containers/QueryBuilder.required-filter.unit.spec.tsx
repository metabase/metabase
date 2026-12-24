import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { getCallFirstStageFilters } from "__support__/server-mocks";
import { screen, waitFor } from "__support__/ui";
import {
  AFTER_RULE,
  BEFORE_RULE,
  DEFAULT_SEGMENT_ID,
  createRequiredFilterDatabase,
} from "metabase/querying/required-filter/test-utils";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import { createMockUnsavedCard } from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  PRODUCTS_ID,
  SAMPLE_DB_ID,
} from "metabase-types/api/mocks/presets";

import { TEST_STRUCTURED_CARD, setup } from "./test-utils";

registerVisualizations();

const getDatasetCalls = () =>
  fetchMock.callHistory.calls("path:/api/dataset", { method: "POST" });

describe("QueryBuilder > required filter", () => {
  it("adds the required filter from the empty state trigger and runs the query", async () => {
    await setup({
      card: null,
      database: {
        ...createRequiredFilterDatabase({
          required_filter_field_id: ORDERS.TOTAL,
          required_filter_default: null,
        }),
        auto_run_queries: true,
      },
      initialRoute: `/question#?db=${SAMPLE_DB_ID}&table=${ORDERS_ID}`,
    });

    expect(screen.getByTestId("required-filter-pill")).toHaveTextContent(
      "Total (required)",
    );
    const trigger = await screen.findByRole("button", { name: "Total" });
    expect(screen.getByText(/to run this question/)).toHaveTextContent(
      "Pick a value for Total above to run this question",
    );
    expect(screen.queryByText(/To run your code/)).not.toBeInTheDocument();
    expect(getDatasetCalls()).toHaveLength(0);

    await userEvent.click(trigger);
    expect(
      await screen.findByTestId("filter-picker-dropdown"),
    ).toBeInTheDocument();
    expect(getDatasetCalls()).toHaveLength(0);
    const minInput = await screen.findByPlaceholderText("Min");
    await waitFor(() => expect(minInput).toHaveFocus());
    await userEvent.type(minInput, "10");
    await userEvent.type(screen.getByPlaceholderText("Max"), "100");
    await userEvent.click(screen.getByRole("button", { name: "Add filter" }));

    await waitFor(() => expect(getDatasetCalls()).toHaveLength(1));
    const [call] = getDatasetCalls();
    expect(getCallFirstStageFilters(call)).toEqual([
      ["segment", expect.anything(), DEFAULT_SEGMENT_ID],
      [
        "between",
        expect.anything(),
        ["field", expect.anything(), ORDERS.TOTAL],
        10,
        100,
      ],
    ]);
    expect(
      screen.queryByTestId("required-filter-pill"),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Total" }),
    ).not.toBeInTheDocument();
  });

  it("renders plain text with no trigger when the question is not editable", async () => {
    const database = createRequiredFilterDatabase({
      required_filter_default: null,
    });
    const databaseWithoutProducts = {
      ...database,
      tables: database.tables?.filter((table) => table.name !== "PRODUCTS"),
    };
    const joinedCard = createMockUnsavedCard({
      dataset_query: Lib.toJsQuery(
        Lib.createTestQuery(SAMPLE_PROVIDER, {
          stages: [
            {
              source: { type: "table", id: ORDERS_ID },
              joins: [
                {
                  source: { type: "table", id: PRODUCTS_ID },
                  strategy: "left-join",
                },
              ],
            },
          ],
        }),
      ),
    });
    await setup({
      card: joinedCard,
      database: databaseWithoutProducts,
    });

    expect(
      await screen.findByText(
        "Add a filter on Created At to run this question",
      ),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Created At" }),
    ).not.toBeInTheDocument();
  });

  it("sends the id of a question that predates the rule as question-id when an edit of it runs", async () => {
    const savedCard = {
      ...TEST_STRUCTURED_CARD,
      created_at: BEFORE_RULE,
    };
    const editedCard = createMockUnsavedCard({
      original_card_id: TEST_STRUCTURED_CARD.id,
      dataset_query: Lib.toJsQuery(
        Lib.createTestQuery(SAMPLE_PROVIDER, {
          stages: [{ source: { type: "table", id: ORDERS_ID }, limit: 2 }],
        }),
      ),
    });
    await setup({
      card: editedCard,
      additionalCards: [savedCard],
      database: createRequiredFilterDatabase(),
    });

    const [call] = getDatasetCalls();
    expect(new URL(call.url).searchParams.get("question-id")).toBe(
      String(TEST_STRUCTURED_CARD.id),
    );
  });

  it("sends no question-id when an edit of a question created after the rule runs", async () => {
    const savedCard = { ...TEST_STRUCTURED_CARD, created_at: AFTER_RULE };
    const editedCard = createMockUnsavedCard({
      original_card_id: TEST_STRUCTURED_CARD.id,
      dataset_query: Lib.toJsQuery(
        Lib.createTestQuery(SAMPLE_PROVIDER, {
          stages: [
            {
              source: { type: "table", id: ORDERS_ID },
              filters: [
                {
                  type: "operator",
                  operator: ">",
                  args: [
                    { type: "column", fieldId: ORDERS.CREATED_AT },
                    { type: "literal", value: "2024-01-01" },
                  ],
                },
              ],
              limit: 2,
            },
          ],
        }),
      ),
    });
    await setup({
      card: editedCard,
      additionalCards: [savedCard],
      database: createRequiredFilterDatabase(),
    });

    const [call] = getDatasetCalls();
    expect(new URL(call.url).searchParams.has("question-id")).toBe(false);
  });

  it("sends no question-id when a new question runs", async () => {
    await setup({
      card: null,
      initialRoute: `/question#?db=${SAMPLE_DB_ID}&table=${ORDERS_ID}`,
    });

    const [call] = getDatasetCalls();
    expect(new URL(call.url).search).toBe("");
  });
});
