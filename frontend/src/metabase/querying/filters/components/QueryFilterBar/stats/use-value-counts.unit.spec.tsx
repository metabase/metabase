import fetchMock from "fetch-mock";

import { setupAdhocStatsQueryEndpoint } from "__support__/server-mocks";
import { act, renderWithProviders, waitFor } from "__support__/ui";
import { delay } from "metabase/utils/promise";
import * as Lib from "metabase-lib";
import { createMockDataset } from "metabase-types/api/mocks";

import {
  createQuery,
  findStringColumn,
  storeInitialState,
} from "../../FilterPicker/test-utils";

import { SlowRunContext, StatsContextProvider } from "./StatsContext";
import { createAutoRunQuery } from "./test-utils";
import { STATS_TIMEOUT_MS } from "./use-stats-data";
import { useValueCounts } from "./use-value-counts";

const STATS_PATH = "path:/api/dataset/stats";

type SetupOpts = {
  query?: Lib.Query;
  hasColumn?: boolean;
  isSlowRun?: boolean;
};

const findCategoryColumn = (query: Lib.Query) =>
  findStringColumn(query, "PRODUCTS", "CATEGORY");

const setup = ({
  query = createAutoRunQuery(),
  hasColumn = true,
  isSlowRun = false,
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
  const renderCounts = (query: Lib.Query, isSlowRun: boolean) => (
    <SlowRunContext value={isSlowRun}>
      <StatsContextProvider>
        <Counts query={query} />
      </StatsContextProvider>
    </SlowRunContext>
  );
  const { rerender } = renderWithProviders(renderCounts(query, isSlowRun), {
    storeInitialState,
  });

  const sendQuery = (
    nextQuery: Lib.Query,
    { isSlowRun: nextIsSlowRun = isSlowRun }: { isSlowRun?: boolean } = {},
  ) => rerender(renderCounts(nextQuery, nextIsSlowRun));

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

  it("does not ask for stats when the last run of the query was slow", async () => {
    setupAdhocStatsQueryEndpoint(createMockDataset());

    const { result } = setup({ isSlowRun: true });
    await waitForPendingRequests();

    expect(result.current).toBeNull();
    expect(fetchMock.callHistory.called(STATS_PATH)).toBe(false);
  });

  it("keeps the stats it has when the run gets slow, and asks for no new ones", async () => {
    setupAdhocStatsQueryEndpoint(
      createMockDataset({ data: { rows: [["Gadget", 53]] } }),
    );
    const query = createAutoRunQuery();
    const { result, sendQuery } = setup({ query });
    await waitFor(() =>
      expect(result.current).toEqual(new Map([["Gadget", 53]])),
    );

    sendQuery(query, { isSlowRun: true });
    await waitForPendingRequests();
    expect(result.current).toEqual(new Map([["Gadget", 53]]));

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
      { isSlowRun: true },
    );
    await waitForPendingRequests();

    expect(result.current).toBeNull();
    expect(fetchMock.callHistory.calls(STATS_PATH)).toHaveLength(1);
  });

  it("asks for stats once the run is fast again", async () => {
    setupAdhocStatsQueryEndpoint(
      createMockDataset({ data: { rows: [["Gadget", 53]] } }),
    );
    const query = createAutoRunQuery();
    const { result, sendQuery } = setup({ query, isSlowRun: true });
    await waitForPendingRequests();
    expect(fetchMock.callHistory.called(STATS_PATH)).toBe(false);

    sendQuery(query, { isSlowRun: false });

    await waitFor(() =>
      expect(result.current).toEqual(new Map([["Gadget", 53]])),
    );
    expect(fetchMock.callHistory.calls(STATS_PATH)).toHaveLength(1);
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
});
