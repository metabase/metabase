import fetchMock from "fetch-mock";

import { setupAdhocStatsQueryEndpoint } from "__support__/server-mocks";
import { act, renderHookWithProviders, waitFor } from "__support__/ui";
import type * as Lib from "metabase-lib";
import { createMockDataset } from "metabase-types/api/mocks";

import {
  createQuery,
  findStringColumn,
  storeInitialState,
} from "../../FilterPicker/test-utils";

import { createAutoRunQuery } from "./test-utils";
import { STATS_TIMEOUT_MS } from "./use-stats-data";
import { useValueCounts } from "./use-value-counts";

const STATS_PATH = "path:/api/dataset/stats";

type SetupOpts = {
  query?: Lib.Query;
  hasColumn?: boolean;
};

const setup = ({
  query = createAutoRunQuery(),
  hasColumn = true,
}: SetupOpts = {}) => {
  const column = findStringColumn(query, "PRODUCTS", "CATEGORY");

  const { result } = renderHookWithProviders(
    () =>
      useValueCounts({
        query,
        stageIndex: 0,
        column: hasColumn ? column : null,
      }),
    { storeInitialState },
  );

  return { result };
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

  it("does not ask for stats without a column", () => {
    setupAdhocStatsQueryEndpoint(createMockDataset());

    const { result } = setup({ hasColumn: false });

    expect(result.current).toBeNull();
    expect(fetchMock.callHistory.called(STATS_PATH)).toBe(false);
  });

  it("does not ask for stats when the database does not run queries automatically", () => {
    setupAdhocStatsQueryEndpoint(createMockDataset());

    const { result } = setup({ query: createQuery() });

    expect(result.current).toBeNull();
    expect(fetchMock.callHistory.called(STATS_PATH)).toBe(false);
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
