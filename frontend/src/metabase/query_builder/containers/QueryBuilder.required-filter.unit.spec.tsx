import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  getCallFirstStageFilters,
  setupAdhocQueryDownloadEndpoint,
  setupCardQueryDownloadEndpoint,
  setupCardQueryEndpoints,
  setupLastDownloadFormatEndpoints,
} from "__support__/server-mocks";
import {
  act,
  mockGetBoundingClientRect,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import {
  AFTER_RULE,
  BEFORE_RULE,
  DEFAULT_SEGMENT_ID,
  createRequiredFilterDatabase,
} from "metabase/querying/required-filter/test-utils";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import { loadVisualizationComponents } from "metabase/viz-core";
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
    expect(
      within(filterStep).queryByLabelText("Clear all filters"),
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

  it("downloads csv via the stored card endpoint on a display-only edit of an unfiltered post-rule copy", async () => {
    const unfilteredQuery = Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [{ source: { type: "table", id: ORDERS_ID } }],
    });
    const savedCard = {
      ...TEST_STRUCTURED_CARD,
      created_at: AFTER_RULE,
      dataset_query: Lib.toJsQuery(unfilteredQuery),
    };
    const visualEditCard = createMockUnsavedCard({
      original_card_id: savedCard.id,
      display: "bar",
      dataset_query: Lib.toJsQuery(unfilteredQuery),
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

    setupCardQueryEndpoints(savedCard, dataset);
    setupCardQueryDownloadEndpoint(savedCard, "csv");
    setupAdhocQueryDownloadEndpoint("csv", 400);
    setupLastDownloadFormatEndpoints();

    const { store } = await setup({
      card: visualEditCard,
      additionalCards: [savedCard],
      database: createRequiredFilterDatabase({
        required_filter_default: null,
      }),
      dataset,
    });
    await waitForQueryToFinish(store);

    await userEvent.click(
      await screen.findByTestId("question-results-download-button"),
    );
    await userEvent.click(await screen.findByText(".csv"));
    await userEvent.click(screen.getByTestId("download-results-button"));
    await fetchMock.callHistory.flush();

    expect(
      fetchMock.callHistory.calls(`path:/api/card/${savedCard.id}/query/csv`),
    ).toHaveLength(1);
    expect(fetchMock.callHistory.calls("path:/api/dataset/csv")).toHaveLength(
      0,
    );
  });

  describe("pin map tiles", () => {
    const mapSettings = {
      "map.type": "pin" as const,
      "map.pin_type": "tiles" as const,
      "map.latitude_column": "SUBTOTAL",
      "map.longitude_column": "TOTAL",
    };

    const mapDataset = createMockDataset({
      row_count: 1,
      data: {
        cols: [
          createMockColumn({
            id: ORDERS.SUBTOTAL,
            name: "SUBTOTAL",
            base_type: "type/Float",
            semantic_type: "type/Latitude",
            field_ref: ["field", ORDERS.SUBTOTAL, null],
          }),
          createMockColumn({
            id: ORDERS.TOTAL,
            name: "TOTAL",
            base_type: "type/Float",
            semantic_type: "type/Longitude",
            field_ref: ["field", ORDERS.TOTAL, null],
          }),
        ],
        rows: [[37.7749, -122.4194]],
      },
    });

    beforeAll(() => loadVisualizationComponents(["map"]));

    beforeEach(() => {
      jest
        .spyOn(HTMLElement.prototype, "clientWidth", "get")
        .mockReturnValue(800);
      jest
        .spyOn(HTMLElement.prototype, "clientHeight", "get")
        .mockReturnValue(600);
      jest
        .spyOn(HTMLElement.prototype, "offsetWidth", "get")
        .mockReturnValue(800);
      jest
        .spyOn(HTMLElement.prototype, "offsetHeight", "get")
        .mockReturnValue(600);
      mockGetBoundingClientRect({ width: 800, height: 600 });
    });

    afterEach(() => {
      jest.restoreAllMocks();
    });

    it("includes question-id on ad-hoc pin map tile requests when editing a pre-existing question", async () => {
      const savedCard = {
        ...TEST_STRUCTURED_CARD,
        display: "map" as const,
        visualization_settings: mapSettings,
        created_at: BEFORE_RULE,
      };
      const editedCard = createMockUnsavedCard({
        original_card_id: savedCard.id,
        display: "map",
        visualization_settings: mapSettings,
        dataset_query: Lib.toJsQuery(
          Lib.createTestQuery(SAMPLE_PROVIDER, {
            stages: [{ source: { type: "table", id: ORDERS_ID }, limit: 2000 }],
          }),
        ),
      });

      const { store } = await setup({
        card: editedCard,
        additionalCards: [savedCard],
        database: createRequiredFilterDatabase({
          required_filter_default: null,
        }),
        dataset: mapDataset,
      });
      await waitForQueryToFinish(store);

      await waitFor(() =>
        expect(
          screen
            .getAllByRole("presentation")
            .some(
              (tile) =>
                tile.getAttribute("src")?.startsWith("/api/tiles/") &&
                new URL(
                  String(tile.getAttribute("src")),
                  "http://localhost",
                ).searchParams.get("question-id") === String(savedCard.id),
            ),
        ).toBe(true),
      );
    });

    it("uses the stored card tile route on a display-only switch to Pin Map of an unfiltered post-rule copy", async () => {
      const unfilteredQuery = Lib.createTestQuery(SAMPLE_PROVIDER, {
        stages: [{ source: { type: "table", id: ORDERS_ID } }],
      });
      const savedCard = {
        ...TEST_STRUCTURED_CARD,
        created_at: AFTER_RULE,
        dataset_query: Lib.toJsQuery(unfilteredQuery),
      };
      const visualEditPinMap = createMockUnsavedCard({
        original_card_id: savedCard.id,
        display: "map",
        visualization_settings: mapSettings,
        dataset_query: Lib.toJsQuery(unfilteredQuery),
      });

      setupCardQueryEndpoints(savedCard, mapDataset);

      const { store } = await setup({
        card: visualEditPinMap,
        additionalCards: [savedCard],
        database: {
          ...createRequiredFilterDatabase({
            required_filter_default: null,
          }),
          auto_run_queries: false,
        },
        dataset: mapDataset,
      });
      await waitForQueryToFinish(store);

      const hasStoredCardTiles = () =>
        screen
          .getAllByRole("presentation")
          .some((tile) =>
            tile.getAttribute("src")?.startsWith(`/api/tiles/${savedCard.id}/`),
          );

      await waitFor(() => expect(hasStoredCardTiles()).toBe(true));

      const currentQuestion = checkNotNull(getQuestion(store.getState()));
      const filteredQuery = Lib.createTestQuery(SAMPLE_PROVIDER, {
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
          },
        ],
      });
      await act(async () => {
        await store.dispatch(
          updateQuestion(currentQuestion.setQuery(filteredQuery), {
            run: false,
          }),
        );
      });

      expect(hasStoredCardTiles()).toBe(true);
    });
  });
});
