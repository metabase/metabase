import fetchMock from "fetch-mock";
import _ from "underscore";

import { getStore } from "__support__/entities-store";
import { createMockMetadata } from "__support__/metadata";
import {
  setupDashboardQueryMetadataEndpoint,
  setupDashboardsEndpoints,
  setupDatabaseEndpoints,
  setupGoalSourceResultsEndpoint,
} from "__support__/server-mocks";
import type { StoreSeedState } from "__support__/state";
import {
  createMockDashboardState,
  createMockSettingsState,
  createMockState,
  createMockStoreDashboard,
} from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import { renderHookWithProviders, waitFor } from "__support__/ui";
import { Api } from "metabase/api";
import { DashboardClickAction } from "metabase/dashboard/click-behavior/DashboardClickAction";
import { useClickBehaviorData } from "metabase/dashboard/hooks/use-click-behavior-data";
import type { DashboardState, State } from "metabase/redux/store";
import { isQuestionDashCard } from "metabase/utils/dashboard";
import { defer } from "metabase/utils/promise";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type {
  Dashboard,
  DashboardCard,
  GoalSegment,
  NormalizedQueryParameter,
  VisualizationSettings,
} from "metabase-types/api";
import {
  createMockCard,
  createMockDashboard,
  createMockDashboardCard,
  createMockDashboardQueryMetadata,
  createMockDashboardTab,
  createMockDataset,
  createMockParameter,
  createMockParameterMapping,
  createMockVirtualCard,
  createMockVirtualDashCard,
  createMockVisualizerDashboardCard,
} from "metabase-types/api/mocks";
import { createSampleDatabase } from "metabase-types/api/mocks/presets";

import { dashboardReducers } from "../reducers";
import { getLastSeenTabDashcards } from "../selectors";

import {
  fetchCardDataAction,
  fetchDashboard,
  fetchDashboardCardData,
  reloadDashboardCards,
} from "./data-fetching";
import { setParameterValue } from "./parameters";

type SetupOpts = {
  dashboards?: Dashboard[];
  dashboard?: DashboardState;
};

function setup({
  dashboards = [],
  dashboard = createMockDashboardState(),
}: SetupOpts = {}) {
  const database = createSampleDatabase();
  const state = {
    dashboard,
    entities: createMockEntitiesState({
      databases: [database],
    }),
    settings: createMockSettingsState(),
  };

  const store = getStore(
    {
      [Api.reducerPath]: Api.reducer,
      dashboard: dashboardReducers,
      entities: (state = {}) => state,
      settings: (state = {}) => state,
    },
    state,
    [Api.middleware],
  );

  setupDatabaseEndpoints(database);
  setupDashboardsEndpoints(dashboards);
  dashboards.forEach((dashboard) => {
    setupDashboardQueryMetadataEndpoint(
      dashboard,
      createMockDashboardQueryMetadata({ databases: [database] }),
    );
  });

  return store;
}

describe("fetchDashboard", () => {
  describe("while the query metadata is still loading (DSN-749)", () => {
    let queryMetadataRequest = defer();

    const setupDeferredQueryMetadata = (dashboardId: number) => {
      queryMetadataRequest = defer();
      fetchMock.get(`path:/api/dashboard/${dashboardId}/query_metadata`, () =>
        queryMetadataRequest.promise.then(() =>
          createMockDashboardQueryMetadata(),
        ),
      );
    };

    // Never leave the request pending, or teardown waits on it when a test fails.
    afterEach(() => queryMetadataRequest.resolve());

    it("publishes the dashboard layout before the fetch finishes", async () => {
      const dashboard = createMockDashboard({
        id: 1,
        dashcards: [createMockDashboardCard({ id: 10, dashboard_id: 1 })],
      });
      const store = setup();
      setupDashboardsEndpoints([dashboard]);
      setupDeferredQueryMetadata(1);

      const fetchResult = store.dispatch(
        fetchDashboard({ dashId: 1, queryParams: {}, options: {} }),
      );

      // The skeleton can draw the real layout while the dashboard still loads.
      await waitFor(() => {
        expect(getLastSeenTabDashcards(store.getState(), 1)).toHaveLength(1);
      });
      expect(store.getState().dashboard.dashboardId).toBeNull();

      queryMetadataRequest.resolve();
      await expect(fetchResult).resolves.toHaveProperty(
        "type",
        "metabase/dashboard/FETCH_DASHBOARD/fulfilled",
      );
      expect(store.getState().dashboard.dashboardId).toBe(1);
    });

    it("does not publish the layout early when refetching a dashboard that is already on screen", async () => {
      const store = setup({
        dashboard: createMockDashboardState({
          dashboardId: 1,
          dashboards: {
            1: createMockStoreDashboard({ id: 1, name: "Old", dashcards: [] }),
          },
        }),
      });
      setupDashboardsEndpoints([createMockDashboard({ id: 1, name: "New" })]);
      setupDeferredQueryMetadata(1);

      const fetchResult = store.dispatch(
        fetchDashboard({ dashId: 1, queryParams: {}, options: {} }),
      );

      await waitFor(() => {
        expect(
          fetchMock.callHistory.called("path:/api/dashboard/1/query_metadata"),
        ).toBe(true);
      });
      // Let the dashboard GET resolve before checking nothing was merged early.
      await new Promise((resolve) => setTimeout(resolve, 0));
      expect(store.getState().dashboard.dashboards[1].name).toBe("Old");

      queryMetadataRequest.resolve();
      await fetchResult;
      expect(store.getState().dashboard.dashboards[1].name).toBe("New");
    });
  });

  it("should cancel previous dashboard fetch when a new one is initiated (metabase#35959)", async () => {
    const store = setup({
      dashboards: [
        createMockDashboard({ id: 1 }),
        createMockDashboard({ id: 2 }),
      ],
    });

    const firstFetch = store.dispatch(
      fetchDashboard({
        dashId: 1,
        queryParams: {},
        options: {},
      }),
    );

    const secondFetch = store.dispatch(
      fetchDashboard({
        dashId: 2,
        queryParams: {},
        options: {},
      }),
    );

    await expect(firstFetch).resolves.toHaveProperty(
      "type",
      "metabase/dashboard/FETCH_DASHBOARD/rejected",
    );

    await expect(secondFetch).resolves.toMatchObject({
      type: "metabase/dashboard/FETCH_DASHBOARD/fulfilled",
      payload: {
        dashboardId: 2,
        dashboard: {
          id: 2,
        },
      },
    });
  });

  it("should not cancel an in-flight request when re-dispatched with the same parameters (#70534)", async () => {
    fetchMock.post("/api/dashboard/1/dashcard/1/card/1/query", () => {
      return new Promise((res) => {
        setTimeout(() => {
          res({ foo: true });
        }, 300);
      });
    });

    const sleep = (delay: number) =>
      new Promise<void>((res) => setTimeout(res, delay));

    const DASHBOARD = createMockDashboard({
      id: 1,
      dashcards: [createMockDashboardCard()],
    });
    const dashcard = DASHBOARD.dashcards[0];
    if (!isQuestionDashCard(dashcard)) {
      throw new Error("Expected question dashcard");
    }

    const store = setup({
      dashboards: [DASHBOARD],
      dashboard: createMockDashboardState({
        dashboardId: DASHBOARD.id,
        dashboards: {
          [DASHBOARD.id]: createMockStoreDashboard({
            ...DASHBOARD,
            dashcards: DASHBOARD.dashcards.map((dashcard) => dashcard.id),
          }),
        },
      }),
    });

    const firstFetch = store.dispatch(
      fetchCardDataAction({
        card: dashcard.card,
        dashcard,
        options: {},
      }),
    );

    await sleep(50);

    // Same card, same params: should return early (no cancel, no restart)
    const secondFetch = store.dispatch(
      fetchCardDataAction({
        card: dashcard.card,
        dashcard,
        options: {},
      }),
    );
    await sleep(50);

    const thirdFetch = store.dispatch(
      fetchCardDataAction({
        card: dashcard.card,
        dashcard,
        options: {},
      }),
    );

    const firstResult = await firstFetch;
    const secondResult = await secondFetch;
    const thirdResult = await thirdFetch;

    // The first fetch completes normally (never cancelled)
    expect(firstResult.payload).toMatchObject({ result: { foo: true } });
    // The second and third fetches returned early because the first was
    // already in-flight with matching parameters
    expect(secondResult.payload).toBeUndefined();
    expect(thirdResult.payload).toBeUndefined();
  });

  it("should not wait for an in-flight request of another store with the same parameters", async () => {
    const firstStoreResponse = defer<{ foo: string }>();
    fetchMock.postOnce(
      "/api/dashboard/1/dashcard/1/card/1/query",
      () => firstStoreResponse.promise,
    );
    fetchMock.post("/api/dashboard/1/dashcard/1/card/1/query", {
      foo: "second store",
    });

    const DASHBOARD = createMockDashboard({
      id: 1,
      dashcards: [createMockDashboardCard()],
    });
    const dashcard = DASHBOARD.dashcards[0];
    if (!isQuestionDashCard(dashcard)) {
      throw new Error("Expected question dashcard");
    }
    const firstStore = setup({
      dashboards: [DASHBOARD],
      dashboard: createMockDashboardState({
        dashboardId: DASHBOARD.id,
        dashboards: {
          [DASHBOARD.id]: createMockStoreDashboard({
            ...DASHBOARD,
            dashcards: DASHBOARD.dashcards.map((dashcard) => dashcard.id),
          }),
        },
      }),
    });
    const secondStore = getStore(
      {
        [Api.reducerPath]: Api.reducer,
        dashboard: dashboardReducers,
        entities: (state = {}) => state,
        settings: (state = {}) => state,
      },
      firstStore.getState(),
      [Api.middleware],
    );

    const firstFetch = firstStore.dispatch(
      fetchCardDataAction({ card: dashcard.card, dashcard, options: {} }),
    );
    await waitFor(() => {
      expect(
        fetchMock.callHistory.calls("/api/dashboard/1/dashcard/1/card/1/query"),
      ).toHaveLength(1);
    });

    const secondResult = await secondStore.dispatch(
      fetchCardDataAction({ card: dashcard.card, dashcard, options: {} }),
    );
    firstStoreResponse.resolve({ foo: "first store" });
    const firstResult = await firstFetch;

    expect(secondResult.payload).toMatchObject({
      result: { foo: "second store" },
    });
    expect(firstResult.payload).toMatchObject({ result: null });
  });

  it("should cancel an in-flight request when re-dispatched with different parameters", async () => {
    fetchMock.post("/api/dashboard/1/dashcard/1/card/1/query", () => {
      return new Promise((res) => {
        setTimeout(() => {
          res({ foo: true });
        }, 300);
      });
    });

    const sleep = (delay: number) =>
      new Promise<void>((res) => setTimeout(res, delay));

    const DASHBOARD = createMockDashboard({
      id: 1,
      parameters: [{ id: "param1", name: "P1", slug: "p1", type: "id" }],
      dashcards: [
        createMockDashboardCard({
          parameter_mappings: [
            {
              card_id: 1,
              parameter_id: "param1",
              target: ["variable", ["template-tag", "foo"]],
            },
          ],
        }),
      ],
    });
    const dashcard = DASHBOARD.dashcards[0];
    if (!isQuestionDashCard(dashcard)) {
      throw new Error("Expected question dashcard");
    }

    const store = setup({
      dashboards: [DASHBOARD],
      dashboard: createMockDashboardState({
        dashboardId: DASHBOARD.id,
        dashboards: {
          [DASHBOARD.id]: createMockStoreDashboard({
            ...DASHBOARD,
            dashcards: DASHBOARD.dashcards.map((dc) => dc.id),
          }),
        },
        parameterValues: { param1: "value1" },
      }),
    });

    // Start first fetch with param1=value1
    const firstFetch = store.dispatch(
      fetchCardDataAction({
        card: dashcard.card,
        dashcard,
        options: {},
      }),
    );

    await sleep(50);

    // Change parameter value to simulate a filter change
    store.dispatch({
      type: "metabase/dashboard/SET_PARAMETER_VALUES",
      payload: { param1: "value2" },
    });

    // Second fetch with different params should cancel the first
    const secondFetch = store.dispatch(
      fetchCardDataAction({
        card: dashcard.card,
        dashcard,
        options: {},
      }),
    );

    const firstResult = await firstFetch;
    const secondResult = await secondFetch;

    // First fetch was cancelled because parameters changed
    expect(firstResult.payload).toMatchObject({ result: null });
    // Second fetch completes with the API response
    expect(secondResult.payload).toMatchObject({ result: { foo: true } });
  });

  it("loads an embedded dashboard with virtual cards without mutating the frozen RTK response", async () => {
    // RTK Query freezes its cached responses, so the virtual-card merge must
    // not mutate the returned dashcards in place (metabase public/embed/x-ray
    // dashboards otherwise fail to load).
    const token = "header.payload.signature";
    const dashboard = createMockDashboard({
      // Unjustified type cast. FIXME
      id: token as unknown as number,
      dashcards: [
        createMockVirtualDashCard({
          id: 1,
          visualization_settings: {
            virtual_card: createMockVirtualCard({ display: "heading" }),
            text: "A heading",
          },
        }),
      ],
    });

    fetchMock.get(`path:/api/embed/dashboard/${token}`, dashboard);

    const store = setup();

    const result = await store.dispatch(
      fetchDashboard({
        dashId: token,
        queryParams: {},
        options: {},
      }),
    );

    expect(result.type).toBe("metabase/dashboard/FETCH_DASHBOARD/fulfilled");
  });

  it("loads no click behavior link targets for a static embedded dashboard", async () => {
    const token = "header.payload.signature";
    const dashboard = createMockDashboard({
      id: token,
      dashcards: [
        createMockDashboardCard({
          id: 1,
          visualization_settings: {
            click_behavior: {
              type: "link",
              linkType: "dashboard",
              targetId: 2,
              parameterMapping: {},
            },
          },
        }),
        createMockDashboardCard({
          id: 2,
          visualization_settings: {
            click_behavior: {
              type: "link",
              linkType: "question",
              targetId: 3,
              parameterMapping: {},
            },
          },
        }),
      ],
    });
    fetchMock.get(`path:/api/embed/dashboard/${token}`, dashboard);

    const store = setup({
      dashboard: createMockDashboardState({
        linkTargets: {
          dashboards: { 2: createMockDashboard({ id: 2 }) },
          questions: { 3: createMockCard({ id: 3 }) },
        },
      }),
    });

    const result = await store.dispatch(
      fetchDashboard({ dashId: token, queryParams: {}, options: {} }),
    );

    expect(result.type).toBe("metabase/dashboard/FETCH_DASHBOARD/fulfilled");
    expect(store.getState().dashboard.linkTargets).toEqual({
      dashboards: {},
      questions: {},
    });
  });

  it("leaves no click action for dashboard and question links on a static embedded dashboard", async () => {
    const token = "header.payload.signature";
    const linkTo = (
      linkType: "dashboard" | "question",
      targetId: number,
    ): VisualizationSettings => ({
      click_behavior: {
        type: "link",
        linkType,
        targetId,
        parameterMapping: {},
      },
    });
    // The embed API returns numeric ids, like the backend does.
    const dashboard = createMockDashboard({
      id: 42,
      dashcards: [
        createMockDashboardCard({
          id: 1,
          dashboard_id: 42,
          card_id: 11,
          card: createMockCard({ id: 11, display: "line" }),
          visualization_settings: linkTo("dashboard", 2),
        }),
        createMockDashboardCard({
          id: 2,
          dashboard_id: 42,
          card_id: 12,
          card: createMockCard({ id: 12, display: "line" }),
          visualization_settings: linkTo("question", 3),
        }),
      ],
    });
    const embedQueryPath = (dashcardId: number, cardId: number) =>
      `path:/api/embed/dashboard/${token}/dashcard/${dashcardId}/card/${cardId}`;
    const dashboardQueryRoute =
      "express:/api/dashboard/:id/dashcard/:dashcardId/card/:cardId/query";
    fetchMock.get(`path:/api/embed/dashboard/${token}`, dashboard);
    const dataset = createMockDataset({
      data: { rows: [["Example"]] },
      row_count: 1,
    });
    fetchMock.get(embedQueryPath(1, 11), dataset);
    fetchMock.get(embedQueryPath(2, 12), dataset);
    fetchMock.post(dashboardQueryRoute, dataset);
    const store = setup({
      dashboard: createMockDashboardState({
        linkTargets: {
          dashboards: { 2: createMockDashboard({ id: 2 }) },
          questions: { 3: createMockCard({ id: 3 }) },
        },
      }),
    });
    await store.dispatch(
      fetchDashboard({ dashId: token, queryParams: {}, options: {} }),
    );

    for (const dashcardId of [1, 2]) {
      const dashcard = store.getState().dashboard.dashcards[dashcardId];
      if (!isQuestionDashCard(dashcard)) {
        throw new Error("Expected a question dashcard");
      }
      const result = await store
        .dispatch(
          fetchCardDataAction({ card: dashcard.card, dashcard, options: {} }),
        )
        .unwrap();
      expect(result).toMatchObject({ result: dataset });
    }
    expect(fetchMock.callHistory.called(embedQueryPath(1, 11))).toBe(true);
    expect(fetchMock.callHistory.called(embedQueryPath(2, 12))).toBe(true);
    expect(fetchMock.callHistory.called(dashboardQueryRoute)).toBe(false);

    const getClickActions = (dashcardId: number) => {
      const { result } = renderHookWithProviders(
        () => useClickBehaviorData({ dashcardId }),
        {
          storeInitialState: createMockState({
            dashboard: store.getState().dashboard,
          }),
        },
      );
      const settings = checkNotNull(
        dashboard.dashcards.find(({ id }) => id === dashcardId),
      ).visualization_settings;
      return DashboardClickAction({
        question: new Question(createMockCard(), createMockMetadata()),
        clicked: {
          settings,
          extraData: result.current.getExtraDataForClick({ settings }),
        },
      });
    };

    expect(getClickActions(1)).toEqual([]);
    expect(getClickActions(2)).toEqual([]);
  });

  it("uses a prefetched dashboard instead of re-fetching it", async () => {
    const dashboard = createMockDashboard({ id: 1, name: "Prefetched" });

    // setup() mocks GET /api/dashboard/1, so reaching it here would succeed —
    // the assertion below proves the prefetched path skips it entirely.
    const store = setup({ dashboards: [dashboard] });

    const result = await store.dispatch(
      fetchDashboard({
        dashId: 1,
        queryParams: {},
        options: { prefetchedDashboard: dashboard },
      }),
    );

    expect(result.type).toBe("metabase/dashboard/FETCH_DASHBOARD/fulfilled");
    expect(result.payload).toMatchObject({
      dashboardId: 1,
      dashboard: { id: 1, name: "Prefetched" },
    });
    expect(
      fetchMock.callHistory.called("path:/api/dashboard/1", { method: "GET" }),
    ).toBe(false);
  });
});

/**
 * Creates a dispatch/getState pair that runs thunks against the mock dashboard
 * `state` but routes RTK Query lifecycle actions to a real (api-only) store, so
 * the RTK-backed dashcard query endpoints execute. The dashboard `dashcardData`
 * reducer is intentionally bypassed: these concurrency tests only assert on
 * the requests that get made, not on the dashboard state.
 */
function createMockDispatch(getMockState: () => Partial<State>) {
  const apiStore = getStore({ [Api.reducerPath]: Api.reducer }, {}, [
    Api.middleware,
  ]);

  const getState = (): Partial<State> => ({
    ...getMockState(),
    [Api.reducerPath]: apiStore.getState()[Api.reducerPath],
  });

  const dispatch = (action: any): any => {
    if (typeof action === "function") {
      return action(dispatch, getState);
    }
    // RTK Query lifecycle actions need the real api store + middleware; other
    // (dashboard) plain actions don't affect what these tests assert.
    if (
      typeof action?.type === "string" &&
      action.type.startsWith(`${Api.reducerPath}/`)
    ) {
      return apiStore.dispatch(action);
    }
    return Promise.resolve(action);
  };

  return { dispatch, getState };
}

function setupConcurrencyTest(dashboardId: number, cardCount: number) {
  let currentConcurrent = 0;
  let maxConcurrent = 0;

  const database = createSampleDatabase();
  const dashcards = Array.from({ length: cardCount }, (_, i) =>
    createMockDashboardCard({
      id: i + 1,
      card_id: i + 1,
      dashboard_id: dashboardId,
      card: createMockCard({ id: i + 1 }),
    }),
  );

  dashcards.forEach((dashcard) => {
    fetchMock.post(
      `/api/dashboard/${dashboardId}/dashcard/${dashcard.id}/card/${dashcard.card_id}/query`,
      () =>
        new Promise((resolve) => {
          currentConcurrent++;
          maxConcurrent = Math.max(maxConcurrent, currentConcurrent);
          setTimeout(() => {
            currentConcurrent--;
            resolve({ data: [] });
          }, 50);
        }),
    );
  });

  const DASHBOARD = createMockDashboard({ id: dashboardId, dashcards });
  const state: Partial<StoreSeedState> = {
    dashboard: createMockDashboardState({
      dashboardId: DASHBOARD.id,
      dashboards: {
        [DASHBOARD.id]: createMockStoreDashboard({
          ...DASHBOARD,
          dashcards: dashcards.map((dc) => dc.id),
        }),
      },
      dashcards: Object.fromEntries(dashcards.map((dc) => [dc.id, dc])),
    }),
    entities: createMockEntitiesState({ databases: [database] }),
    settings: createMockSettingsState(),
  };

  const { dispatch, getState } = createMockDispatch(() => state);

  return { dispatch, getState, getMaxConcurrent: () => maxConcurrent };
}

describe("fetchDashboardCardData", () => {
  it("should fetch the cards of an x-ray dashboard from top to bottom", async () => {
    const dashboardId = "/auto/dashboard/table/1";
    // Cards are stored in id order, but laid out in a different order
    const positions = [
      { row: 8, col: 0 },
      { row: 0, col: 6 },
      { row: 4, col: 12 },
      { row: 0, col: 0 },
      { row: 12, col: 0 },
      { row: 4, col: 0 },
      { row: 8, col: 12 },
      { row: 0, col: 12 },
    ];
    const dashcards = positions.map(({ row, col }, index) =>
      createMockDashboardCard({
        id: index + 1,
        card_id: index + 1,
        dashboard_id: dashboardId,
        row,
        col,
        card: createMockCard({
          id: index + 1,
          dataset_query: Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
            query: `SELECT 'card-${index + 1}'`,
          }),
        }),
      }),
    );

    // Only the first request succeeds, so only the card fetched first has data
    const requestedCardIds: number[] = [];
    fetchMock.post("path:/api/dataset", ({ options }) => {
      const match = String(options.body).match(/card-(\d+)/);
      requestedCardIds.push(Number(match?.[1]));
      return requestedCardIds.length === 1
        ? { data: { rows: [[1]], cols: [] } }
        : { status: 500, body: { message: "Query failed" } };
    });

    const DASHBOARD = createMockDashboard({ id: dashboardId, dashcards });
    const store = setup({
      dashboard: createMockDashboardState({
        dashboardId: DASHBOARD.id,
        dashboards: {
          [DASHBOARD.id]: createMockStoreDashboard({
            ...DASHBOARD,
            dashcards: dashcards.map((dc) => dc.id),
          }),
        },
        dashcards: Object.fromEntries(dashcards.map((dc) => [dc.id, dc])),
      }),
    });

    await store.dispatch(fetchDashboardCardData());

    expect(requestedCardIds).toEqual([4, 2, 8, 6, 3, 1, 7, 5]);

    const { dashcardData } = store.getState().dashboard;
    expect(dashcardData[4][4]).not.toHaveProperty("error");
    expect(dashcardData[4][4]).toHaveProperty("data.rows", [[1]]);
    [1, 2, 3, 5, 6, 7, 8].forEach((id) => {
      expect(dashcardData[id][id]).toHaveProperty(
        "error.data.message",
        "Query failed",
      );
    });
  });

  it("should make at most 5 api calls simultaneously", async () => {
    const { dispatch, getState, getMaxConcurrent } = setupConcurrencyTest(
      100,
      8,
    );

    // Unjustified type cast. FIXME
    await fetchDashboardCardData()(dispatch as never, getState as never);

    expect(getMaxConcurrent()).toBe(5);
  });

  it("should not cancel in-flight requests from other tabs on tab switch (#70534)", async () => {
    const dashboardId = 300;
    const tab1 = createMockDashboardTab({
      id: 1,
      dashboard_id: dashboardId,
      name: "Tab 1",
    });
    const tab2 = createMockDashboardTab({
      id: 2,
      dashboard_id: dashboardId,
      name: "Tab 2",
    });

    const tab1Card = createMockDashboardCard({
      id: 10,
      card_id: 10,
      dashboard_id: dashboardId,
      dashboard_tab_id: tab1.id,
      card: createMockCard({ id: 10 }),
    });
    const tab2Card = createMockDashboardCard({
      id: 20,
      card_id: 20,
      dashboard_id: dashboardId,
      dashboard_tab_id: tab2.id,
      card: createMockCard({ id: 20 }),
    });

    let tab1QueryCount = 0;
    fetchMock.post(
      `/api/dashboard/${dashboardId}/dashcard/${tab1Card.id}/card/${tab1Card.card_id}/query`,
      () =>
        new Promise((resolve) => {
          tab1QueryCount++;
          // Slow query on Tab 1 (simulates a pivot table). Must be long
          // enough that the request is still in-flight when we navigate
          // back to Tab 1 in the test below.
          setTimeout(() => resolve({ data: [] }), 500);
        }),
    );
    fetchMock.post(
      `/api/dashboard/${dashboardId}/dashcard/${tab2Card.id}/card/${tab2Card.card_id}/query`,
      () =>
        new Promise((resolve) => {
          setTimeout(() => resolve({ data: [] }), 20);
        }),
    );

    const database = createSampleDatabase();
    const dashcards = [tab1Card, tab2Card];
    const DASHBOARD = createMockDashboard({
      id: dashboardId,
      tabs: [tab1, tab2],
      dashcards,
    });

    const state: Partial<StoreSeedState> = {
      dashboard: createMockDashboardState({
        dashboardId: DASHBOARD.id,
        selectedTabId: tab1.id,
        dashboards: {
          [DASHBOARD.id]: createMockStoreDashboard({
            ...DASHBOARD,
            dashcards: dashcards.map((dc) => dc.id),
          }),
        },
        dashcards: Object.fromEntries(dashcards.map((dc) => [dc.id, dc])),
      }),
      entities: createMockEntitiesState({ databases: [database] }),
      settings: createMockSettingsState(),
    };

    const { dispatch, getState } = createMockDispatch(() => state);

    // Start loading Tab 1 (slow query)
    const tab1Fetch = fetchDashboardCardData()(
      // Unjustified type cast. FIXME
      dispatch as never,
      // Unjustified type cast. FIXME
      getState as never,
    );

    // Wait a bit to let Tab 1 request start, but not finish
    await new Promise<void>((res) => setTimeout(res, 50));

    // Switch to Tab 2
    (state.dashboard as DashboardState).selectedTabId = tab2.id;
    const tab2Fetch = fetchDashboardCardData()(
      // Unjustified type cast. FIXME
      dispatch as never,
      // Unjustified type cast. FIXME
      getState as never,
    );

    // Wait for Tab 2's fast query to finish, while Tab 1 is still in-flight
    await tab2Fetch;
    expect(tab1QueryCount).toBe(1);

    // Navigate back to Tab 1 while its query is still running. The
    // in-flight request should be detected as a duplicate (same parameters)
    // and reused — no new query execution.
    (state.dashboard as DashboardState).selectedTabId = tab1.id;
    const backToTab1Fetch = fetchDashboardCardData()(
      // Unjustified type cast. FIXME
      dispatch as never,
      // Unjustified type cast. FIXME
      getState as never,
    );

    await Promise.all([tab1Fetch, backToTab1Fetch]);

    // Tab 1's query should have been called exactly once across the entire
    // sequence: initial load -> switch to Tab 2 -> switch back to Tab 1.
    // Before the fix, the batch cancellation loop would cancel Tab 1's
    // in-flight request, causing a re-execution on return.
    expect(tab1QueryCount).toBe(1);
  });
});

describe("fetchCardDataAction with goal references", () => {
  const DASHBOARD_ID = 5;
  const QUERY_URL = `/api/dashboard/${DASHBOARD_ID}/dashcard/1/card/1/query`;
  const SERIES_QUERY_URL = `/api/dashboard/${DASHBOARD_ID}/dashcard/1/card/2/query`;
  const GOAL_SOURCE_RESULTS_URL = "path:/api/dynamic-goal/values";

  const REF_SEGMENTS: GoalSegment[] = [
    { min: 0, max: { type: "card", id: 9, column: "total" }, color: "red" },
  ];

  it("fetches the goal source results of a dashcard next to its query", async () => {
    const { store, card, dashcard } = setupGaugeDashcard({
      cardSettings: { "gauge.segments": REF_SEGMENTS },
    });

    await store.dispatch(fetchCardDataAction({ card, dashcard, options: {} }));

    expect(fetchMock.callHistory.called(QUERY_URL)).toBe(true);
    expect(await getGoalSourceBodies()).toEqual([
      { sources: [{ type: "card", id: 9 }], dashboard_id: DASHBOARD_ID },
    ]);
  });

  it("fetches the goal source results of the unsaved dashcard settings", async () => {
    const { store, card, dashcard } = setupGaugeDashcard({
      cardSettings: {},
      unsavedDashcardSettings: { "gauge.segments": REF_SEGMENTS },
    });

    await store.dispatch(fetchCardDataAction({ card, dashcard, options: {} }));

    expect(await getGoalSourceBodies()).toEqual([
      { sources: [{ type: "card", id: 9 }], dashboard_id: DASHBOARD_ID },
    ]);
  });

  it("fetches the goal source results again when the query runs again", async () => {
    const { store, card, dashcard } = setupGaugeDashcard({
      cardSettings: { "gauge.segments": REF_SEGMENTS },
    });

    await store.dispatch(fetchCardDataAction({ card, dashcard, options: {} }));
    await waitForGoalSourceCalls(1);
    await store.dispatch(
      fetchCardDataAction({ card, dashcard, options: { reload: true } }),
    );
    await waitForGoalSourceCalls(2);

    expect(fetchMock.callHistory.calls(QUERY_URL)).toHaveLength(2);
    expect(await getGoalSourceBodies()).toEqual([
      { sources: [{ type: "card", id: 9 }], dashboard_id: DASHBOARD_ID },
      { sources: [{ type: "card", id: 9 }], dashboard_id: DASHBOARD_ID },
    ]);
  });

  it("does not fetch the goal source results again when the dashcard reuses its last result", async () => {
    const { store, card, dashcard } = setupGaugeDashcard({
      cardSettings: { "gauge.segments": REF_SEGMENTS },
    });

    await store.dispatch(fetchCardDataAction({ card, dashcard, options: {} }));
    await waitForGoalSourceCalls(1);
    await store.dispatch(fetchCardDataAction({ card, dashcard, options: {} }));

    expect(fetchMock.callHistory.calls(QUERY_URL)).toHaveLength(1);
    expect(getGoalSourceCalls()).toHaveLength(1);
  });

  it("fetches the goal source results again when the dashcard ignores the cache", async () => {
    const { store, card, dashcard } = setupGaugeDashcard({
      cardSettings: { "gauge.segments": REF_SEGMENTS },
    });

    await store.dispatch(fetchCardDataAction({ card, dashcard, options: {} }));
    await waitForGoalSourceCalls(1);
    await store.dispatch(
      fetchCardDataAction({
        card,
        dashcard,
        options: { reload: true, ignoreCache: true },
      }),
    );
    await waitForGoalSourceCalls(2);

    expect(await getGoalSourceBodies()).toEqual([
      { sources: [{ type: "card", id: 9 }], dashboard_id: DASHBOARD_ID },
      {
        sources: [{ type: "card", id: 9 }],
        dashboard_id: DASHBOARD_ID,
        ignore_cache: true,
      },
    ]);
  });

  it("does not fetch goal source results for a dashcard without goal references", async () => {
    const { store, card, dashcard } = setupGaugeDashcard({
      cardSettings: {
        "gauge.segments": [{ min: 0, max: 10, color: "red" }],
      },
    });

    await store.dispatch(fetchCardDataAction({ card, dashcard, options: {} }));

    expect(fetchMock.callHistory.called(QUERY_URL)).toBe(true);
    expect(getGoalSourceCalls()).toHaveLength(0);
  });

  it("does not fetch goal source results for a scalar dashcard with series", async () => {
    const { store, card, dashcard } = setupScalarDashcardWithSeries();

    await store.dispatch(fetchCardDataAction({ card, dashcard, options: {} }));

    expect(fetchMock.callHistory.called(QUERY_URL)).toBe(true);
    expect(getGoalSourceCalls()).toHaveLength(0);
  });

  it("fetches the goal source results of a visualizer dashcard's chart", async () => {
    const { store, card, dashcard } = setupVisualizerDashcard();

    await store.dispatch(fetchCardDataAction({ card, dashcard, options: {} }));

    expect(await getGoalSourceBodies()).toEqual([
      { sources: [{ type: "card", id: 9 }], dashboard_id: DASHBOARD_ID },
    ]);
  });

  it("does not fetch goal source results for a visualizer dashcard's series card", async () => {
    const { store, seriesCard, dashcard } = setupVisualizerDashcard();

    await store.dispatch(
      fetchCardDataAction({ card: seriesCard, dashcard, options: {} }),
    );

    expect(fetchMock.callHistory.called(SERIES_QUERY_URL)).toBe(true);
    expect(getGoalSourceCalls()).toHaveLength(0);
  });

  function setupGaugeDashcard({
    cardSettings,
    unsavedDashcardSettings,
  }: {
    cardSettings: VisualizationSettings;
    unsavedDashcardSettings?: VisualizationSettings;
  }) {
    const card = createMockCard({
      id: 1,
      display: "gauge",
      visualization_settings: cardSettings,
    });
    const savedDashcard = createMockDashboardCard({
      id: 1,
      card_id: card.id,
      dashboard_id: DASHBOARD_ID,
      card,
    });
    const dashcard =
      unsavedDashcardSettings != null
        ? { ...savedDashcard, visualization_settings: unsavedDashcardSettings }
        : savedDashcard;
    const store = setupDashcardStore({ dashcard });

    return { store, card, dashcard };
  }

  function setupScalarDashcardWithSeries() {
    const card = createMockCard({
      id: 1,
      display: "scalar",
      visualization_settings: {
        "scalar.segments": [
          {
            min: 0,
            max: { type: "card", id: 9, column: "total" },
            color: "red",
          },
        ],
      },
    });
    const seriesCard = createMockCard({ id: 2, display: "scalar" });
    const dashcard = createMockDashboardCard({
      id: 1,
      card_id: card.id,
      dashboard_id: DASHBOARD_ID,
      card,
      series: [seriesCard],
    });
    const store = setupDashcardStore({ dashcard });

    return { store, card, dashcard };
  }

  function setupVisualizerDashcard() {
    const card = createMockCard({ id: 1, display: "table" });
    const seriesCard = createMockCard({ id: 2, display: "table" });
    const dashcard = createMockVisualizerDashboardCard({
      id: 1,
      card_id: card.id,
      dashboard_id: DASHBOARD_ID,
      card,
      series: [seriesCard],
      visualization_settings: {
        visualization: {
          display: "gauge",
          columnValuesMapping: {},
          settings: { "gauge.segments": REF_SEGMENTS },
        },
      },
    });
    const store = setupDashcardStore({ dashcard });

    return { store, card, seriesCard, dashcard };
  }

  function setupDashcardStore({ dashcard }: { dashcard: DashboardCard }) {
    const dashboard = createMockDashboard({
      id: DASHBOARD_ID,
      dashcards: [dashcard],
    });

    const store = setup({
      dashboards: [dashboard],
      dashboard: createMockDashboardState({
        dashboardId: DASHBOARD_ID,
        dashboards: {
          [DASHBOARD_ID]: createMockStoreDashboard({
            ...dashboard,
            dashcards: [dashcard.id],
          }),
        },
        dashcards: { [dashcard.id]: dashcard },
      }),
    });

    fetchMock.post(QUERY_URL, { data: [] });
    fetchMock.post(SERIES_QUERY_URL, { data: [] });
    setupGoalSourceResultsEndpoint({});

    return store;
  }

  function getGoalSourceCalls() {
    return fetchMock.callHistory.calls(GOAL_SOURCE_RESULTS_URL);
  }

  async function waitForGoalSourceCalls(count: number) {
    await waitFor(() => expect(getGoalSourceCalls()).toHaveLength(count));
  }

  function getGoalSourceBodies(): Promise<unknown[]> {
    return Promise.all(
      getGoalSourceCalls().map((call): Promise<unknown> => {
        return call.request?.json() ?? Promise.resolve(undefined);
      }),
    );
  }
});

function setupDashboardWithCards({
  dashboardId,
  cardCount,
  loadingIds = [],
}: {
  dashboardId: number;
  cardCount: number;
  loadingIds?: number[];
}) {
  const dashcards = Array.from({ length: cardCount }, (_, i) =>
    createMockDashboardCard({
      id: i + 1,
      card_id: i + 1,
      dashboard_id: dashboardId,
      card: createMockCard({ id: i + 1 }),
    }),
  );
  const dashboard = createMockDashboard({ id: dashboardId, dashcards });

  const store = setup({
    dashboard: createMockDashboardState({
      dashboardId,
      dashboards: {
        [dashboardId]: createMockStoreDashboard({
          ...dashboard,
          dashcards: dashcards.map((dashcard) => dashcard.id),
        }),
      },
      dashcards: Object.fromEntries(
        dashcards.map((dashcard) => [dashcard.id, dashcard]),
      ),
      loadingDashCards: {
        loadingIds,
        loadingStatus: loadingIds.length > 0 ? "running" : "idle",
        startTime: null,
        endTime: null,
      },
    }),
  });

  const getQueryUrl = (dashcardId: number) =>
    `path:/api/dashboard/${dashboardId}/dashcard/${dashcardId}/card/${dashcardId}/query`;

  return { store, dashcards, getQueryUrl };
}

describe("fetchDashboardCardData > dashcard queries", () => {
  it("should pass the same dashboard_load_id to every query to enable metadata cache sharing", async () => {
    const { store, dashcards, getQueryUrl } = setupDashboardWithCards({
      dashboardId: 400,
      cardCount: 2,
    });
    dashcards.forEach((dashcard) =>
      fetchMock.post(getQueryUrl(dashcard.id), createMockDataset()),
    );

    await store.dispatch(fetchDashboardCardData());

    const loadIds = dashcards.map((dashcard) => {
      const body: unknown = JSON.parse(
        String(
          fetchMock.callHistory.lastCall(getQueryUrl(dashcard.id))?.options
            .body,
        ),
      );
      return body != null &&
        typeof body === "object" &&
        "dashboard_load_id" in body
        ? body.dashboard_load_id
        : undefined;
    });

    expect(loadIds[0]).toHaveLength(36); // uuid length
    expect(loadIds[1]).toBe(loadIds[0]);
  });

  it("should not refetch cards that are still loading when refreshing (metabase#12578, metabase#62170)", async () => {
    const { store, dashcards, getQueryUrl } = setupDashboardWithCards({
      dashboardId: 500,
      cardCount: 2,
      loadingIds: [1],
    });
    dashcards.forEach((dashcard) =>
      fetchMock.post(getQueryUrl(dashcard.id), createMockDataset()),
    );

    await store.dispatch(
      fetchDashboardCardData({ isRefreshing: true, reload: true }),
    );

    expect(fetchMock.callHistory.calls(getQueryUrl(1))).toHaveLength(0);
    expect(fetchMock.callHistory.calls(getQueryUrl(2))).toHaveLength(1);
  });

  it("should load the other cards when some cards are broken (metabase#13736)", async () => {
    const { store, getQueryUrl } = setupDashboardWithCards({
      dashboardId: 600,
      cardCount: 2,
    });
    fetchMock.post(getQueryUrl(1), {
      status: 500,
      body: { cause: "some error", data: {}, message: "some error" },
    });
    const successfulDataset = createMockDataset();
    fetchMock.post(getQueryUrl(2), successfulDataset);

    await store.dispatch(fetchDashboardCardData());

    const { dashcardData } = store.getState().dashboard;
    expect(dashcardData[1][1]).toMatchObject({
      error: {
        status: 500,
        data: { cause: "some error", data: {}, message: "some error" },
      },
    });
    expect(dashcardData[2][2]).toEqual(successfulDataset);
  });
});

describe("fetchCardDataAction", () => {
  it("should not rerun a query with unset values when the last result lists the same parameters in another order (metabase#39863)", async () => {
    const dashboardId = 400;
    // Clojure maps stop preserving insertion order at nine entries.
    const parameters = _.range(1, 10).map((index) =>
      createMockParameter({
        id: String(index),
        slug: `filter-${index}`,
        type: "number/<=",
      }),
    );
    const card = createMockCard({ id: 40 });
    const dashcard = createMockDashboardCard({
      id: 41,
      card_id: card.id,
      dashboard_id: dashboardId,
      card,
      parameter_mappings: parameters.map((parameter, index) =>
        createMockParameterMapping({
          parameter_id: parameter.id,
          card_id: card.id,
          target: ["dimension", ["field", index + 1, null]],
        }),
      ),
    });
    const store = setup({
      dashboard: createMockDashboardState({
        dashboardId,
        dashboards: {
          [dashboardId]: createMockStoreDashboard({
            id: dashboardId,
            dashcards: [dashcard.id],
            parameters,
          }),
        },
        dashcards: { [dashcard.id]: dashcard },
        parameterValues: { [parameters[0].id]: [10] },
      }),
    });

    const queryUrl = `path:/api/dashboard/${dashboardId}/dashcard/${dashcard.id}/card/${card.id}/query`;
    const expectedParameters = parameters.map(
      (parameter, index): NormalizedQueryParameter => ({
        id: parameter.id,
        type: "number/<=",
        target: ["dimension", ["field", index + 1, null]],
        ...(index === 0 ? { value: [10] } : {}),
      }),
    );
    let responseParameters = expectedParameters;
    fetchMock.post(
      queryUrl,
      () =>
        createMockDataset({
          json_query: {
            ...card.dataset_query,
            parameters: responseParameters
              .map((parameter) => ({
                ...parameter,
                value: parameter.value ?? null,
              }))
              .reverse(),
          },
        }),
      { delay: 100 },
    );
    const getLastQueryBody = () => {
      const call = checkNotNull(fetchMock.callHistory.lastCall(queryUrl));
      const body: unknown = JSON.parse(String(call.options.body));
      return body;
    };

    await store.dispatch(fetchCardDataAction({ card, dashcard, options: {} }));
    expect(fetchMock.callHistory.calls(queryUrl)).toHaveLength(1);
    expect(getLastQueryBody()).toEqual(
      expect.objectContaining({ parameters: expectedParameters }),
    );

    await store.dispatch(fetchCardDataAction({ card, dashcard, options: {} }));
    expect(fetchMock.callHistory.calls(queryUrl)).toHaveLength(1);

    await store.dispatch(setParameterValue(parameters[0].id, [20]));
    responseParameters = expectedParameters.map((parameter, index) =>
      index === 0 ? { ...parameter, value: [20] } : parameter,
    );
    await store.dispatch(fetchCardDataAction({ card, dashcard, options: {} }));
    expect(fetchMock.callHistory.calls(queryUrl)).toHaveLength(2);
    expect(getLastQueryBody()).toEqual(
      expect.objectContaining({
        parameters: responseParameters,
      }),
    );

    await store.dispatch(fetchCardDataAction({ card, dashcard, options: {} }));
    expect(fetchMock.callHistory.calls(queryUrl)).toHaveLength(2);
  });
});

describe("reloadDashboardCards", () => {
  it("should make at most 5 api calls simultaneously", async () => {
    const { dispatch, getState, getMaxConcurrent } = setupConcurrencyTest(
      200,
      8,
    );

    // Unjustified type cast. FIXME
    await reloadDashboardCards()(dispatch as never, getState as never);

    expect(getMaxConcurrent()).toBe(5);
  });
});
