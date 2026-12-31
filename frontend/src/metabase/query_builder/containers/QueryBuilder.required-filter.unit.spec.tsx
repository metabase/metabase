import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { getCallFirstStageFilters } from "__support__/server-mocks";
import { act, screen, waitFor, within } from "__support__/ui";
import {
  AFTER_RULE,
  BEFORE_RULE,
  DEFAULT_SEGMENT_ID,
  createRequiredFilterDatabase,
} from "metabase/querying/required-filter/test-utils";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import {
  createMockColumn,
  createMockDataset,
  createMockUnsavedCard,
} from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  PRODUCTS_ID,
  SAMPLE_DB_ID,
} from "metabase-types/api/mocks/presets";

import { updateQuestion } from "../actions";
import { getQuestion } from "../store/selectors";

import {
  TEST_STRUCTURED_CARD,
  setup,
  waitForQueryToFinish,
} from "./test-utils";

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
    const visibilityControl = screen.getByTestId("filters-visibility-control");
    expect(visibilityControl).toHaveAttribute("data-expanded", "true");
    expect(visibilityControl).toBeDisabled();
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
    expect(screen.getByTestId("filters-visibility-control")).toBeEnabled();
    const filterPanel = screen.getByTestId("qb-filters-panel");
    const totalPill = within(filterPanel)
      .getAllByTestId("filter-pill")
      .find((pill) => pill.textContent?.includes("Total"));
    expect(totalPill).toBeDefined();
    expect(
      totalPill && within(totalPill).queryByLabelText("Remove filter"),
    ).toBeNull();

    await userEvent.click(
      within(filterPanel).getByLabelText("Clear all filters"),
    );

    expect(await screen.findByTestId("required-filter-pill")).toHaveTextContent(
      "Total (required)",
    );
    expect(screen.getByText(/to run this question/)).toHaveTextContent(
      "Pick a value for Total above to run this question",
    );
    expect(screen.getByTestId("filters-visibility-control")).toBeDisabled();
    expect(getDatasetCalls()).toHaveLength(1);
  });

  it("shows the required filter pill in the notebook FilterBarStep and locks the added required filter", async () => {
    await setup({
      card: null,
      database: {
        ...createRequiredFilterDatabase({
          required_filter_field_id: ORDERS.TOTAL,
          required_filter_default: null,
          default_segment_id: null,
        }),
        auto_run_queries: true,
      },
      initialRoute: `/question/notebook#?db=${SAMPLE_DB_ID}&table=${ORDERS_ID}`,
    });

    const filterStep = await screen.findByTestId("notebook-filter-bar");
    const pill = within(filterStep).getByTestId("required-filter-pill");
    expect(pill).toHaveTextContent("Total (required)");

    await userEvent.click(pill);
    const minInput = await screen.findByPlaceholderText("Min");
    await userEvent.type(minInput, "10");
    await userEvent.type(screen.getByPlaceholderText("Max"), "100");
    await userEvent.click(screen.getByRole("button", { name: "Add filter" }));

    await waitFor(() =>
      expect(
        within(filterStep).queryByTestId("required-filter-pill"),
      ).not.toBeInTheDocument(),
    );
    expect(within(filterStep).getByTestId("filter-pill")).toHaveTextContent(
      /Total/,
    );
    expect(
      within(filterStep).queryByLabelText("Remove filter"),
    ).not.toBeInTheDocument();

    await userEvent.click(
      within(filterStep).getByLabelText("Clear all filters"),
    );

    expect(
      await within(filterStep).findByTestId("required-filter-pill"),
    ).toHaveTextContent("Total (required)");
    expect(
      within(filterStep).queryByTestId("filter-pill"),
    ).not.toBeInTheDocument();
  });

  it("clears stale query results when an update introduces a required-filter violation with auto-run off", async () => {
    const database = {
      ...createRequiredFilterDatabase({
        required_filter_field_id: ORDERS.TOTAL,
        required_filter_default: null,
        default_segment_id: null,
      }),
      auto_run_queries: false,
    };
    const filteredQuery = Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          filters: [
            {
              type: "operator",
              operator: ">",
              args: [
                { type: "column", fieldId: ORDERS.TOTAL },
                { type: "literal", value: 10 },
              ],
            },
          ],
        },
      ],
    });
    const dataset = createMockDataset({
      row_count: 1,
      data: {
        cols: [
          createMockColumn({ id: ORDERS.ID, name: "ID" }),
          createMockColumn({ id: ORDERS.TOTAL, name: "TOTAL" }),
        ],
        rows: [[1, 42]],
      },
    });
    const { store } = await setup({
      card: createMockUnsavedCard({
        dataset_query: Lib.toJsQuery(filteredQuery),
      }),
      database,
      dataset,
    });
    await waitForQueryToFinish(store);
    expect(await screen.findByTestId("question-row-count")).toHaveTextContent(
      "Showing 1 row",
    );
    expect(screen.queryByText(/to run this question/)).not.toBeInTheDocument();

    const activeQuestion = checkNotNull(getQuestion(store.getState()));
    const currentQuery = activeQuestion.query();
    const unfilteredQuery = Lib.removeClause(
      currentQuery,
      0,
      Lib.filters(currentQuery, 0)[0],
    );
    await act(async () => {
      await store.dispatch(
        updateQuestion(activeQuestion.setQuery(unfilteredQuery), {
          run: false,
        }),
      );
    });

    expect(screen.queryByTestId("question-row-count")).not.toBeInTheDocument();
    expect(screen.getByText(/to run this question/)).toHaveTextContent(
      "Pick a value for Total above to run this question",
    );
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
