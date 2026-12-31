import fetchMock from "fetch-mock";

import { setupGetTransformEndpoint } from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import { act, renderHookWithProviders, waitFor } from "__support__/ui";
import type { Transform } from "metabase-types/api";
import {
  createMockRemoteSyncWorktree,
  createMockTable,
  createMockTransform,
  createMockTransformRun,
  createMockUser,
} from "metabase-types/api/mocks";

import { POLLING_INTERVAL } from "../constants";

import { useTransformWithPolling } from "./use-transform-with-polling";

const RUNNING = createMockTransform({
  id: 1,
  updated_at: "2026-01-01T00:00:00Z",
  table: null,
  last_run: createMockTransformRun({
    status: "started",
    start_time: "2026-01-02T00:00:00Z",
    end_time: null,
  }),
});

const SUCCEEDED_WITHOUT_TABLE: Transform = {
  ...RUNNING,
  last_run: createMockTransformRun({
    status: "succeeded",
    start_time: "2026-01-02T00:00:00Z",
    end_time: "2026-01-02T00:01:00Z",
  }),
};

const SUCCEEDED_WITH_TABLE: Transform = {
  ...SUCCEEDED_WITHOUT_TABLE,
  table: createMockTable(),
};

type SetupOpts = {
  transform: Transform;
  isDefaultWorktree: boolean;
};

async function setup({ transform, isDefaultWorktree }: SetupOpts) {
  let serverTransform = transform;
  setupGetTransformEndpoint(transform, () => serverTransform);

  const { result } = renderHookWithProviders(
    () => useTransformWithPolling(transform.id),
    {
      storeInitialState: createMockState({
        currentUser: createMockUser({
          is_superuser: true,
          worktree: createMockRemoteSyncWorktree({
            is_default: isDefaultWorktree,
          }),
        }),
      }),
    },
  );
  await waitFor(() => expect(result.current.transform).toEqual(transform));

  return {
    result,
    updateServerTransform: (transform: Transform) => {
      serverTransform = transform;
    },
  };
}

function getRequestCount() {
  return fetchMock.callHistory.calls("path:/api/transform/1").length;
}

async function waitForPollingIntervals(count: number) {
  for (let i = 0; i < count; i++) {
    await act(() => jest.advanceTimersByTimeAsync(POLLING_INTERVAL));
  }
}

describe("useTransformWithPolling", () => {
  beforeEach(() => {
    jest.useFakeTimers();
  });

  afterEach(() => {
    jest.useRealTimers();
  });

  it("waits for the target table after a run in the default worktree", async () => {
    const { result, updateServerTransform } = await setup({
      transform: SUCCEEDED_WITHOUT_TABLE,
      isDefaultWorktree: true,
    });
    await waitForPollingIntervals(2);
    expect(getRequestCount()).toBe(3);

    updateServerTransform(SUCCEEDED_WITH_TABLE);
    await waitForPollingIntervals(1);
    await waitFor(() =>
      expect(result.current.transform).toEqual(SUCCEEDED_WITH_TABLE),
    );
    expect(getRequestCount()).toBe(4);

    await waitForPollingIntervals(3);
    expect(getRequestCount()).toBe(4);
  });

  it.each([
    { name: "has a table", finished: SUCCEEDED_WITH_TABLE },
    { name: "has no table", finished: SUCCEEDED_WITHOUT_TABLE },
  ])(
    "stops when a run in a worktree ends and the target $name",
    async ({ finished }) => {
      const { result, updateServerTransform } = await setup({
        transform: RUNNING,
        isDefaultWorktree: false,
      });
      await waitForPollingIntervals(2);
      expect(getRequestCount()).toBe(3);

      updateServerTransform(finished);
      await waitForPollingIntervals(1);
      await waitFor(() => expect(result.current.transform).toEqual(finished));
      expect(getRequestCount()).toBe(4);

      await waitForPollingIntervals(3);
      expect(getRequestCount()).toBe(4);
    },
  );

  it("does not start for a transform without a table that has run in a worktree", async () => {
    await setup({
      transform: SUCCEEDED_WITHOUT_TABLE,
      isDefaultWorktree: false,
    });

    await waitForPollingIntervals(3);
    expect(getRequestCount()).toBe(1);
  });
});
