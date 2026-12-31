import fetchMock from "fetch-mock";

import { createMockMetadata } from "__support__/metadata";
import { setupAdhocStatsQueryEndpoint } from "__support__/server-mocks";
import { act, renderWithProviders, waitFor } from "__support__/ui";
import { createRequiredFilterFixture } from "metabase/querying/required-filter/test-utils";
import { delay } from "metabase/utils/promise";
import * as Lib from "metabase-lib";
import { createMetadataProvider } from "metabase-lib/test-helpers";
import type { CardId } from "metabase-types/api";
import { createMockDataset } from "metabase-types/api/mocks";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import {
  createQuery,
  findStringColumn,
  storeInitialState,
} from "../../FilterPicker/test-utils";

import { StatsContextProvider } from "./StatsContext";
import { StatsRequiredFilterContext } from "./required-filter-context";
import { createAutoRunQuery } from "./test-utils";
import { STATS_TIMEOUT_MS } from "./use-stats-data";
import { useValueCounts } from "./use-value-counts";

const STATS_PATH = "path:/api/dataset/stats";

type SetupOpts = {
  query?: Lib.Query;
  hasColumn?: boolean;
  isEnforced?: boolean;
  editedQuestionId?: CardId;
};

const findCategoryColumn = (query: Lib.Query) =>
  findStringColumn(query, "PRODUCTS", "CATEGORY");

const setup = ({
  query = createAutoRunQuery(),
  hasColumn = true,
  isEnforced = true,
  editedQuestionId,
}: SetupOpts = {}) => {
  const result: { current: ReadonlyMap<string, number> | null } = {
    current: null,
  };
  const Counts = ({ query }: { query: Lib.Query }) => {
    result.current = useValueCounts({
      query,
      stageIndex: 0,
      column: hasColumn ? findCategoryColumn(query) : null,
    });
    return null;
  };
  const renderCounts = (query: Lib.Query) => (
    <StatsRequiredFilterContext value={{ isEnforced, editedQuestionId }}>
      <StatsContextProvider>
        <Counts query={query} />
      </StatsContextProvider>
    </StatsRequiredFilterContext>
  );
  const { rerender } = renderWithProviders(renderCounts(query), {
    storeInitialState,
  });

  const sendQuery = (nextQuery: Lib.Query) => rerender(renderCounts(nextQuery));

  return { result, sendQuery };
};

const waitForPendingRequests = async () => {
  await act(() => delay(0));
  await act(() => fetchMock.callHistory.flush(true));
};

describe("useValueCounts", () => {
  afterEach(() => {
    jest.useRealTimers();
  });

  it("returns the counts when the stats arrive", async () => {
    setupAdhocStatsQueryEndpoint(
      createMockDataset({ data: { rows: [["Gadget", 53]] } }),
    );

    const { result } = setup();

    expect(result.current).toBeNull();
    await waitFor(() =>
      expect(result.current).toEqual(new Map([["Gadget", 53]])),
    );
  });

  it("does not ask for stats without a column", async () => {
    setupAdhocStatsQueryEndpoint(createMockDataset());

    const { result } = setup({ hasColumn: false });
    await waitForPendingRequests();

    expect(result.current).toBeNull();
    expect(fetchMock.callHistory.called(STATS_PATH)).toBe(false);
  });

  it("does not ask for stats when the database does not run queries automatically", async () => {
    setupAdhocStatsQueryEndpoint(createMockDataset());

    const { result } = setup({ query: createQuery() });
    await waitForPendingRequests();

    expect(result.current).toBeNull();
    expect(fetchMock.callHistory.called(STATS_PATH)).toBe(false);
  });

  it("returns nothing when the stats fail", async () => {
    setupAdhocStatsQueryEndpoint(
      createMockDataset({
        error: "Something went wrong",
        data: { rows: [["Gadget", 53]] },
      }),
    );

    const { result } = setup();
    await waitFor(() =>
      expect(fetchMock.callHistory.called(STATS_PATH)).toBe(true),
    );
    await waitForPendingRequests();

    expect(result.current).toBeNull();
  });

  it("asks for stats again when the query changes", async () => {
    setupAdhocStatsQueryEndpoint(
      createMockDataset({ data: { rows: [["Gadget", 53]] } }),
    );
    const query = createAutoRunQuery();
    const { sendQuery } = setup({ query });
    await waitFor(() =>
      expect(fetchMock.callHistory.calls(STATS_PATH)).toHaveLength(1),
    );

    sendQuery(Lib.limit(query, 0, 10));
    await waitForPendingRequests();
    expect(fetchMock.callHistory.calls(STATS_PATH)).toHaveLength(1);

    sendQuery(
      Lib.filter(
        query,
        0,
        Lib.stringFilterClause({
          operator: "=",
          column: findCategoryColumn(query),
          values: ["Gadget"],
          options: {},
        }),
      ),
    );

    await waitFor(() =>
      expect(fetchMock.callHistory.calls(STATS_PATH)).toHaveLength(2),
    );
  });

  it("gives up when the stats take longer than the limit", async () => {
    jest.useFakeTimers();
    setupAdhocStatsQueryEndpoint(
      createMockDataset({ data: { rows: [["Gadget", 53]] } }),
      { delay: STATS_TIMEOUT_MS * 2 },
    );

    const { result } = setup();
    await act(() => jest.advanceTimersByTimeAsync(STATS_TIMEOUT_MS * 3));

    expect(result.current).toBeNull();
    expect(fetchMock.callHistory.calls(STATS_PATH)).toHaveLength(1);
  });

  const createAutoRunRequiredFilterQuery = () => {
    const { database } = createRequiredFilterFixture({
      required_filter_default: null,
    });
    const autoRunMetadata = createMockMetadata({
      databases: [{ ...database, auto_run_queries: true }],
    });
    return Lib.createTestQuery(
      createMetadataProvider({ metadata: autoRunMetadata }),
      { stages: [{ source: { type: "table", id: ORDERS_ID } }] },
    );
  };

  it("does not ask for stats when the stats query violates an enforced required filter", async () => {
    setupAdhocStatsQueryEndpoint(
      createMockDataset({ data: { rows: [["Gadget", 53]] } }),
    );
    const tableQuery = createAutoRunRequiredFilterQuery();

    const { result } = setup({ query: tableQuery, isEnforced: true });
    await waitForPendingRequests();

    expect(result.current).toBeNull();
    expect(fetchMock.callHistory.called(STATS_PATH)).toBe(false);
  });

  it("sends question-id for stats on an exempt pre-existing unfiltered question", async () => {
    setupAdhocStatsQueryEndpoint(
      createMockDataset({ data: { rows: [["Gadget", 53]] } }),
    );
    const tableQuery = createAutoRunRequiredFilterQuery();

    const { result } = setup({
      query: tableQuery,
      isEnforced: false,
      editedQuestionId: 42,
    });

    await waitFor(() =>
      expect(result.current).toEqual(new Map([["Gadget", 53]])),
    );
    const call = fetchMock.callHistory.lastCall(STATS_PATH);
    expect(
      new URL(call?.request?.url ?? "").searchParams.get("question-id"),
    ).toBe("42");
  });
});
