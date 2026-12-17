import fetchMock from "fetch-mock";

import {
  setupAdhocQueryEndpoint,
  setupCardQueryEndpoints,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import { act, renderHookWithProviders, waitFor } from "__support__/ui";
import { Api } from "metabase/api";
import { idTag } from "metabase/api/tags";
import { defer } from "metabase/utils/promise";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type { CardId, Dataset, RawSeries, Table } from "metabase-types/api";
import {
  createMockCard,
  createMockDataset,
  createMockHabitDatasetData,
} from "metabase-types/api/mocks";
import {
  ORDERS,
  ORDERS_ID,
  PRODUCTS_ID,
  createOrdersTable,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { getTableQuery } from "./base-query";
import { getColumnUniqueKey, getHabitDrill, getJsBreakout } from "./test-utils";
import { useAnalysis } from "./use-analysis";

const EVENT_TABLE = createOrdersTable({
  entity_type: "entity/EventTable",
  event_settings: {
    "columns.timestamp": "CREATED_AT",
    "columns.person": "USER_ID",
  },
});

const HABIT_DATASET: Dataset = createMockDataset({
  data: createMockHabitDatasetData([[1, 10]]),
});

const CARD_ID = 7;

const CARD_DATASET: Dataset = createMockDataset({
  data: { ...HABIT_DATASET.data, rows: [[2, 20]] },
});

type SetupOpts = {
  table?: Table;
  isTableLoaded?: boolean;
  dataset?: Parameters<typeof setupAdhocQueryEndpoint>[0];
  cardDataset?: Dataset | Promise<Dataset>;
  storedSettings?: Record<string, unknown>;
  cardId?: CardId;
};

type HookProps = {
  table?: Table;
  storedSettings: Record<string, unknown>;
  cardId?: CardId;
};

const setup = ({
  table = EVENT_TABLE,
  isTableLoaded = true,
  dataset = HABIT_DATASET,
  cardDataset = CARD_DATASET,
  storedSettings = {},
  cardId,
}: SetupOpts) => {
  setupAdhocQueryEndpoint(dataset);
  setupCardQueryEndpoints(createMockCard({ id: CARD_ID }), cardDataset);
  const initialProps: HookProps = {
    table: isTableLoaded ? table : undefined,
    storedSettings,
    cardId,
  };
  // Every render's result, including the ones `rerender` doesn't return.
  const renders: ReturnType<typeof useAnalysis>[] = [];
  const view = renderHookWithProviders(
    (props: HookProps) => {
      const analysis = useAnalysis({
        kind: "habit",
        table: props.table,
        storedSettings: props.storedSettings,
        cardId: props.cardId,
      });
      renders.push(analysis);
      return analysis;
    },
    {
      initialProps,
      storeInitialState: createMockState({
        entities: createMockEntitiesState({
          databases: [createSampleDatabase()],
        }),
      }),
    },
  );
  return { ...view, renders };
};

const getRunRequests = () => fetchMock.callHistory.calls("path:/api/dataset");
const getCardRunRequests = () =>
  fetchMock.callHistory.calls(`path:/api/card/${CARD_ID}/query`);

const getRows = (rawSeries: RawSeries | null) => rawSeries?.[0].data.rows;

describe("useAnalysis", () => {
  it("runs the analysis's query once, and gives its result", async () => {
    const { result } = setup({});

    await waitFor(() => expect(result.current.rawSeries).not.toBeNull());
    expect(result.current.rawSeries?.[0]).toMatchObject({
      card: { name: "How many days did people show up?", display: "bar" },
      data: { rows: [[1, 10]] },
    });
    expect(result.current.dataset?.data.rows).toEqual([[1, 10]]);
    expect(result.current.error).toBeUndefined();
    expect(getRunRequests()).toHaveLength(1);
    expect(await getRunRequests()[0].request?.json()).toMatchObject({
      database: EVENT_TABLE.db_id,
      stages: [{ "source-table": ORDERS_ID }, {}],
    });
  });

  it("gives the analysis to save, with the table's role columns, and without the counting and the drill", () => {
    const { result } = setup({ storedSettings: { granularity: "week" } });

    const tableQuery = getTableQuery(SAMPLE_PROVIDER, ORDERS_ID);
    const {
      counting: _counting,
      drill: _drill,
      ...savedSettings
    } = checkNotNull(result.current.settings);
    expect(result.current.productAnalysis).toEqual({
      kind: "habit",
      ...savedSettings,
    });
    expect(result.current.productAnalysis).toMatchObject({
      "columns.person": getColumnUniqueKey(tableQuery, "USER_ID"),
      "columns.timestamp": getColumnUniqueKey(tableQuery, "CREATED_AT"),
    });
  });

  it("runs the card it's given instead, and shows its result as the card", async () => {
    const { result } = setup({ cardId: CARD_ID });

    await waitFor(() => expect(result.current.rawSeries).not.toBeNull());
    expect(result.current.rawSeries?.[0]).toMatchObject({
      card: { id: CARD_ID, name: "How many days did people show up?" },
      data: { rows: [[2, 20]] },
    });
    expect(getCardRunRequests()).toHaveLength(1);
    expect(getRunRequests()).toHaveLength(0);
  });

  it("runs the card it's given before the table loads, and not again once it has", async () => {
    const { result, rerender } = setup({
      cardId: CARD_ID,
      isTableLoaded: false,
    });

    await waitFor(() => expect(getCardRunRequests()).toHaveLength(1));
    expect(result.current.rawSeries).toBeNull();
    expect(result.current.dataset).toBeUndefined();

    rerender({ table: EVENT_TABLE, storedSettings: {}, cardId: CARD_ID });

    await waitFor(() =>
      expect(getRows(result.current.rawSeries)).toEqual([[2, 20]]),
    );
    expect(getCardRunRequests()).toHaveLength(1);
    expect(getRunRequests()).toHaveLength(0);
  });

  it("keeps the result of the query it ran when the card is given with that query", async () => {
    const { result, rerender } = setup({});
    await waitFor(() =>
      expect(getRows(result.current.rawSeries)).toEqual([[1, 10]]),
    );

    rerender({ table: EVENT_TABLE, storedSettings: {}, cardId: CARD_ID });

    expect(result.current.isRunning).toBe(false);
    expect(getRows(result.current.rawSeries)).toEqual([[1, 10]]);
    expect(result.current.rawSeries?.[0].card.id).toBe(CARD_ID);
    expect(getCardRunRequests()).toHaveLength(0);
    expect(getRunRequests()).toHaveLength(1);
  });

  it("runs the query when the settings change from the card's, and the card when they change back", async () => {
    const { result, rerender } = setup({ cardId: CARD_ID });
    await waitFor(() =>
      expect(getRows(result.current.rawSeries)).toEqual([[2, 20]]),
    );

    rerender({
      table: EVENT_TABLE,
      storedSettings: { granularity: "week" },
    });

    expect(result.current.isRunning).toBe(true);
    expect(result.current.rawSeries).toBeNull();
    await waitFor(() =>
      expect(getRows(result.current.rawSeries)).toEqual([[1, 10]]),
    );
    expect(getRunRequests()).toHaveLength(1);

    rerender({ table: EVENT_TABLE, storedSettings: {}, cardId: CARD_ID });

    await waitFor(() =>
      expect(getRows(result.current.rawSeries)).toEqual([[2, 20]]),
    );
    expect(getRunRequests()).toHaveLength(1);
  });

  it("gives the card's result when the card is renamed while it runs", async () => {
    const cardDataset = defer<Dataset>();
    const { result, store } = setup({
      cardId: CARD_ID,
      cardDataset: cardDataset.promise,
    });
    await waitFor(() => expect(getCardRunRequests()).toHaveLength(1));

    act(() => {
      store.dispatch(Api.util.invalidateTags([idTag("card", CARD_ID)]));
    });
    await act(async () => cardDataset.resolve(CARD_DATASET));

    await waitFor(() =>
      expect(getRows(result.current.rawSeries)).toEqual([[2, 20]]),
    );
    expect(result.current.isRunning).toBe(false);
  });

  it("gives no result while the settings it has aren't the ones it ran", async () => {
    const { result, rerender, renders } = setup({});
    await waitFor(() =>
      expect(getRows(result.current.rawSeries)).toEqual([[1, 10]]),
    );
    const rendersBefore = renders.length;

    rerender({
      table: EVENT_TABLE,
      storedSettings: { granularity: "week" },
    });

    const rendersAfter = renders.slice(rendersBefore);
    expect(rendersAfter.length).toBeGreaterThan(0);
    rendersAfter.forEach((render) => {
      expect(render.isRunning).toBe(true);
      expect(render.rawSeries).toBeNull();
    });
    await waitFor(() => expect(result.current.isRunning).toBe(false));
    expect(result.current.rawSeries?.[0].card.name).toBe(
      "How many weeks did people show up?",
    );
  });

  it("gives only the result of its latest run, while an earlier one is cancelled", async () => {
    const cardDataset = defer<Dataset>();
    const dataset = defer<Dataset>();
    const { result, rerender } = setup({
      cardId: CARD_ID,
      cardDataset: cardDataset.promise,
      dataset: () => dataset.promise,
    });
    await waitFor(() => expect(getCardRunRequests()).toHaveLength(1));

    rerender({
      table: EVENT_TABLE,
      storedSettings: { granularity: "week" },
    });
    await waitFor(() => expect(getRunRequests()).toHaveLength(1));

    expect(result.current.isRunning).toBe(true);
    expect(result.current.error).toBeUndefined();
    await act(async () => cardDataset.resolve(CARD_DATASET));
    expect(result.current.isRunning).toBe(true);
    expect(result.current.rawSeries).toBeNull();

    await act(async () => dataset.resolve(HABIT_DATASET));
    expect(getRows(result.current.rawSeries)).toEqual([[1, 10]]);
    expect(result.current.error).toBeUndefined();
    expect(result.current.isRunning).toBe(false);
  });

  it("computes the settings from the stored ones, and runs with them", async () => {
    const { result } = setup({
      storedSettings: { granularity: "week" },
    });

    expect(result.current.settings).toEqual({
      base_query: expect.anything(),
      "columns.person": expect.any(String),
      "columns.timestamp": expect.any(String),
      date_range: "past90days",
      counting: "person",
      granularity: "week",
      "display.settings": {},
      "display.colors": {},
      drill: null,
      "habit.active": null,
      "habit.values": "count",
      breakout: null,
    });
    await waitFor(() => expect(result.current.rawSeries).not.toBeNull());
    expect(result.current.rawSeries?.[0].card.name).toBe(
      "How many weeks did people show up?",
    );
    const request: unknown = await getRunRequests()[0].request?.json();
    expect(JSON.stringify(request)).toContain('"temporal-unit":"week"');
  });

  it("runs with the stored base query's filters, and gives it as a query", async () => {
    const baseQuery = Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          filters: [
            {
              type: "operator",
              operator: ">",
              args: [
                { type: "column", name: "TOTAL" },
                { type: "literal", value: 100 },
              ],
            },
          ],
        },
      ],
    });
    const { result } = setup({
      storedSettings: { base_query: Lib.toJsQuery(baseQuery) },
    });

    expect(result.current.settings?.base_query).toEqual(
      Lib.toJsQuery(baseQuery),
    );
    const resultBaseQuery = result.current.baseQuery;
    expect(
      resultBaseQuery &&
        Lib.filters(resultBaseQuery, -1).map(
          (filter) => Lib.displayInfo(resultBaseQuery, -1, filter).displayName,
        ),
    ).toEqual(["Total is greater than 100"]);
    await waitFor(() => expect(getRunRequests()).toHaveLength(1));
    const request: unknown = await getRunRequests()[0].request?.json();
    // The stored filter, then the date range's.
    expect(request).toMatchObject({
      stages: [
        {
          filters: [
            [">", {}, ["field", {}, ORDERS.TOTAL], 100],
            expect.anything(),
          ],
        },
        {},
      ],
    });
  });

  it("draws the chart with the user's display settings, and keeps the settings it derives", async () => {
    const { result } = setup({
      storedSettings: {
        "display.settings": {
          "graph.show_values": true,
          // Settings the analysis derives, as a crafted link could give them.
          "graph.y_axis.title_text": "Users",
          series_settings: { people: { color: "#000000" } },
        },
      },
    });

    const { derivedSettings } = checkNotNull(
      result.current.analysisVizSettings,
    );
    expect(derivedSettings).toMatchObject({
      "graph.metrics": ["people"],
      "graph.y_axis.title_text": "People",
    });
    expect(derivedSettings).not.toHaveProperty("graph.show_values");
    const vizSettings = { ...derivedSettings, "graph.show_values": true };
    expect(result.current.vizSettings).toEqual(vizSettings);
    await waitFor(() => expect(result.current.rawSeries).not.toBeNull());
    expect(result.current.rawSeries?.[0].card.visualization_settings).toEqual(
      vizSettings,
    );
  });

  it.each([
    { name: "a chart per group", displaySettings: {}, column: "breakout" },
    {
      name: "one chart when the user turns that off",
      displaySettings: { "small_multiples.column": null },
      column: null,
    },
  ])("draws a breakout as $name", async ({ displaySettings, column }) => {
    const { result } = setup({
      storedSettings: {
        breakout: getJsBreakout(
          getTableQuery(SAMPLE_PROVIDER, ORDERS_ID),
          "Product → Category",
        ),
        "display.settings": displaySettings,
      },
    });

    await waitFor(() => expect(result.current.rawSeries).not.toBeNull());
    expect(
      result.current.rawSeries?.[0].card.visualization_settings,
    ).toMatchObject({
      "graph.dimensions": ["periods", "breakout"],
      "small_multiples.column": column,
    });
  });

  it("derives the chart settings with the picked colors, and gives the color slots", () => {
    const { result } = setup({
      storedSettings: { "display.colors": { series: "#EF8C8C" } },
    });

    expect(
      result.current.analysisVizSettings?.derivedSettings.series_settings
        ?.people,
    ).toMatchObject({ color: "#EF8C8C" });
    expect(result.current.vizSettings?.series_settings?.people).toMatchObject({
      color: "#EF8C8C",
    });
    expect(result.current.colorSlots).toEqual([
      { key: "series", label: "Color", color: "#EF8C8C" },
    ]);
  });

  it("keeps the query and its result for a display change, without running again", async () => {
    const { result, rerender } = setup({});
    await waitFor(() => expect(result.current.rawSeries).not.toBeNull());
    const query = result.current.query;

    rerender({
      table: EVENT_TABLE,
      storedSettings: { "display.settings": { "graph.show_values": true } },
    });

    expect(result.current.query).toBe(query);
    expect(result.current.isRunning).toBe(false);
    expect(
      result.current.rawSeries?.[0].card.visualization_settings,
    ).toMatchObject({ "graph.show_values": true });
    expect(getRunRequests()).toHaveLength(1);
  });

  it("saves the user's display changes with the analysis", () => {
    const { result } = setup({
      storedSettings: {
        "display.settings": { "graph.show_values": true },
        "display.colors": { series: "#EF8C8C" },
      },
    });

    expect(result.current.productAnalysis).toMatchObject({
      "display.settings": { "graph.show_values": true },
      "display.colors": { series: "#EF8C8C" },
    });
  });

  it("keeps the analysis's query for a drill, and gives the drill's own", async () => {
    const { result, rerender } = setup({});
    await waitFor(() => expect(result.current.rawSeries).not.toBeNull());
    const query = checkNotNull(result.current.query);

    rerender({
      table: EVENT_TABLE,
      storedSettings: { drill: getHabitDrill(query, 6) },
    });

    expect(result.current.query).toBe(query);
    const drillQuery = result.current.drill?.query;
    expect(drillQuery).toBeDefined();
    expect(
      drillQuery !== undefined &&
        Lib.areQueriesEqual(Lib.toJsQuery(drillQuery), Lib.toJsQuery(query)),
    ).toBe(false);
    expect(getRunRequests()).toHaveLength(1);
  });

  it("gives the error a run failed with", async () => {
    const { result } = setup({
      dataset: createMockDataset({
        status: "failed",
        error: "The table is gone",
      }),
    });

    await waitFor(() => expect(result.current.error).toBe("The table is gone"));
    expect(result.current.rawSeries).toBeNull();
  });

  it("gives the error a request failed with", async () => {
    const { result } = setup({
      dataset: new Response(
        JSON.stringify({ message: "The database is gone" }),
        { status: 500, headers: { "Content-Type": "application/json" } },
      ),
    });

    await waitFor(() =>
      expect(result.current.error).toBe("The database is gone"),
    );
    expect(result.current.isRunning).toBe(false);
    expect(result.current.rawSeries).toBeNull();
  });

  it("gives an error, without running, when the query can't be built", () => {
    const personColumnKey = getColumnUniqueKey(
      getTableQuery(SAMPLE_PROVIDER, PRODUCTS_ID),
      "CATEGORY",
    );
    const { result } = setup({
      storedSettings: { "columns.person": personColumnKey },
    });

    expect(result.current.query).toBeUndefined();
    expect(result.current.title).toBeUndefined();
    expect(result.current.settings).toMatchObject({
      "columns.person": personColumnKey,
      granularity: "day",
    });
    expect(result.current.isRunning).toBe(false);
    expect(result.current.error).toBe("Couldn't find the Person column");
    expect(getRunRequests()).toHaveLength(0);
  });
});
