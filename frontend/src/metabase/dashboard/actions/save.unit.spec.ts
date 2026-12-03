import fetchMock from "fetch-mock";

import { getStore } from "__support__/entities-store";
import { setupDashboardQueryMetadataEndpoint } from "__support__/server-mocks";
import {
  createMockDashboardState,
  createMockSettingsState,
  createMockStoreDashboard,
} from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import { Api } from "metabase/api";
import type {
  ClickBehavior,
  ClickBehaviorParameterMapping,
  Parameter,
  VisualizationSettings,
} from "metabase-types/api";
import {
  createMockCard,
  createMockDashboard,
  createMockDashboardCard,
  createMockDashboardQueryMetadata,
  createMockParameter,
} from "metabase-types/api/mocks";
import { createSampleDatabase } from "metabase-types/api/mocks/presets";

import { dashboardReducers } from "../reducers";

import { onReplaceAllDashCardVisualizationSettings } from "./core";
import { updateDashboardAndCards } from "./save";

const NEW_DASHCARD_TEMP_ID = -1;
const NEW_DASHCARD_REAL_ID = 99;
const CARD_ID = 1;

type SetupOpts = {
  dashcardVisualizationSettings?: VisualizationSettings;
  parameters?: Parameter[];
};

function setup({
  dashcardVisualizationSettings = {},
  parameters = [],
}: SetupOpts = {}) {
  const database = createSampleDatabase();

  // The card the user added during editing only exists locally, with a
  // temporary negative id. The save response assigns it a real id.
  const tempDashcard = createMockDashboardCard({
    id: NEW_DASHCARD_TEMP_ID,
    card_id: CARD_ID,
    dashboard_id: 1,
    card: createMockCard({ id: CARD_ID }),
    visualization_settings: dashcardVisualizationSettings,
  });

  const savedDashboard = createMockDashboard({
    id: 1,
    name: "Edited",
    dashcards: [
      createMockDashboardCard({
        id: NEW_DASHCARD_REAL_ID,
        card_id: CARD_ID,
        dashboard_id: 1,
        card: createMockCard({ id: CARD_ID }),
      }),
    ],
  });

  const state = {
    dashboard: createMockDashboardState({
      dashboardId: 1,
      dashboards: {
        "1": createMockStoreDashboard({
          id: 1,
          name: "Edited",
          dashcards: [NEW_DASHCARD_TEMP_ID],
          parameters,
        }),
      },
      dashcards: {
        [NEW_DASHCARD_TEMP_ID]: tempDashcard,
      },
      // Differs from the current dashboard (no dashcards), so the save proceeds.
      editingDashboard: createMockDashboard({
        id: 1,
        name: "Original",
        dashcards: [],
      }),
    }),
    entities: createMockEntitiesState({ databases: [database] }),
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

  fetchMock.put("path:/api/dashboard/1", savedDashboard);
  setupDashboardQueryMetadataEndpoint(
    savedDashboard,
    createMockDashboardQueryMetadata({ databases: [database] }),
  );
  fetchMock.post(
    `path:/api/dashboard/1/dashcard/${NEW_DASHCARD_REAL_ID}/card/${CARD_ID}/query`,
    { data: [] },
  );

  return { store };
}

describe("updateDashboardAndCards", () => {
  it("refreshes dashboard state from the save response without re-fetching", async () => {
    const { store } = setup();

    await store.dispatch(updateDashboardAndCards());

    const { dashboards, dashcards } = store.getState().dashboard;

    // The temporary dashcard id was replaced by the real one from the response.
    expect(dashboards["1"]?.dashcards).toEqual([NEW_DASHCARD_REAL_ID]);
    expect(dashcards[NEW_DASHCARD_REAL_ID]).toBeDefined();

    expect(
      fetchMock.callHistory.called("path:/api/dashboard/1", { method: "PUT" }),
    ).toBe(true);
    // The state is rebuilt from the PUT response, so no GET is issued.
    expect(
      fetchMock.callHistory.called("path:/api/dashboard/1", { method: "GET" }),
    ).toBe(false);
  });

  it("keeps an empty card title when the settings modal clears it (metabase#12013, metabase#36788)", () => {
    const { store } = setup();

    store.dispatch(
      onReplaceAllDashCardVisualizationSettings(NEW_DASHCARD_TEMP_ID, {
        "card.title": "",
      }),
    );

    const dashcard = store.getState().dashboard.dashcards[NEW_DASHCARD_TEMP_ID];
    expect(dashcard.visualization_settings).toEqual({ "card.title": "" });
    expect(dashcard.isDirty).toBe(true);
  });

  it("saves an empty card title as an empty string (metabase#12013, metabase#36788)", async () => {
    const { store } = setup({
      dashcardVisualizationSettings: { "card.title": "" },
    });

    await store.dispatch(updateDashboardAndCards());

    const request = fetchMock.callHistory.lastCall("path:/api/dashboard/1", {
      method: "PUT",
    });
    const body = JSON.parse(String(request?.options.body));
    expect(body.dashcards).toEqual([
      expect.objectContaining({
        id: NEW_DASHCARD_TEMP_ID,
        visualization_settings: { "card.title": "" },
      }),
    ]);
  });

  it("drops click behavior mappings from removed filters (metabase#84278)", async () => {
    const parameterMapping: ClickBehaviorParameterMapping = {
      kept: {
        id: "kept",
        source: { id: "kept", name: "Kept", type: "parameter" },
        target: { id: "kept", type: "parameter" },
      },
      removed: {
        id: "removed",
        source: { id: "removed", name: "Removed", type: "parameter" },
        target: { id: "removed", type: "parameter" },
      },
      column: {
        id: "column",
        source: { id: "TOTAL", name: "Total", type: "column" },
        target: { id: "column", type: "parameter" },
      },
    };
    const clickBehavior: ClickBehavior = {
      type: "link",
      linkType: "dashboard",
      targetId: 2,
      parameterMapping,
    };
    const { store } = setup({
      dashcardVisualizationSettings: {
        click_behavior: clickBehavior,
        column_settings: {
          '["name","TOTAL"]': { click_behavior: clickBehavior },
        },
      },
      parameters: [createMockParameter({ id: "kept" })],
    });

    await store.dispatch(updateDashboardAndCards());

    const request = fetchMock.callHistory.lastCall("path:/api/dashboard/1", {
      method: "PUT",
    });
    const body = JSON.parse(String(request?.options.body));
    const savedClickBehavior = {
      ...clickBehavior,
      parameterMapping: {
        kept: parameterMapping.kept,
        column: parameterMapping.column,
      },
    };
    expect(body.dashcards[0].visualization_settings).toEqual({
      click_behavior: savedClickBehavior,
      column_settings: {
        '["name","TOTAL"]': { click_behavior: savedClickBehavior },
      },
    });
  });

  it("saves click behaviors stored without mapping sources (metabase#84278)", async () => {
    const clickBehavior: ClickBehavior = JSON.parse(
      '{"type":"link","linkType":"dashboard","targetId":2,"parameterMapping":{"legacy":{"id":"legacy"}}}',
    );
    const { store } = setup({
      dashcardVisualizationSettings: {
        click_behavior: clickBehavior,
        column_settings: JSON.parse('{"[\\"name\\",\\"TOTAL\\"]":null}'),
      },
    });

    await store.dispatch(updateDashboardAndCards());

    const request = fetchMock.callHistory.lastCall("path:/api/dashboard/1", {
      method: "PUT",
    });
    const body = JSON.parse(String(request?.options.body));
    expect(body.dashcards[0].visualization_settings).toEqual({
      click_behavior: clickBehavior,
      column_settings: { '["name","TOTAL"]': null },
    });
  });

  describe("invalid click behavior", () => {
    const DASHCARD_ID = 5;
    const validClickBehavior: ClickBehavior = {
      type: "link",
      linkType: "url",
      linkTemplate: "https://example.com",
    };
    const invalidClickBehavior: ClickBehavior = {
      type: "link",
      linkType: "url",
      linkTemplate: "",
    };

    function setupClickBehavior(startingClickBehavior?: ClickBehavior) {
      const database = createSampleDatabase();
      const card = createMockCard({ id: CARD_ID });
      const createDashcard = (visualization_settings = {}) =>
        createMockDashboardCard({
          id: DASHCARD_ID,
          card_id: CARD_ID,
          dashboard_id: 1,
          card,
          visualization_settings,
        });

      const savedDashboard = createMockDashboard({
        id: 1,
        dashcards: [createDashcard()],
      });

      const store = getStore(
        {
          [Api.reducerPath]: Api.reducer,
          dashboard: dashboardReducers,
          entities: (state = {}) => state,
          settings: (state = {}) => state,
        },
        {
          dashboard: createMockDashboardState({
            dashboardId: 1,
            dashboards: {
              "1": createMockStoreDashboard({
                id: 1,
                dashcards: [DASHCARD_ID],
              }),
            },
            dashcards: {
              [DASHCARD_ID]: createDashcard({
                click_behavior: invalidClickBehavior,
                other: "setting",
              }),
            },
            editingDashboard: createMockDashboard({
              id: 1,
              dashcards: [
                createDashcard(
                  startingClickBehavior
                    ? { click_behavior: startingClickBehavior }
                    : {},
                ),
              ],
            }),
          }),
          entities: createMockEntitiesState({ databases: [database] }),
          settings: createMockSettingsState(),
        },
        [Api.middleware],
      );

      fetchMock.put("path:/api/dashboard/1", savedDashboard);
      setupDashboardQueryMetadataEndpoint(
        savedDashboard,
        createMockDashboardQueryMetadata({ databases: [database] }),
      );
      fetchMock.post(
        `path:/api/dashboard/1/dashcard/${DASHCARD_ID}/card/${CARD_ID}/query`,
        { data: [] },
      );

      return { store };
    }

    async function getSavedVisualizationSettings(
      startingClickBehavior?: ClickBehavior,
    ) {
      const { store } = setupClickBehavior(startingClickBehavior);
      await store.dispatch(updateDashboardAndCards());

      const call = fetchMock.callHistory.lastCall("path:/api/dashboard/1", {
        method: "PUT",
      });
      const body = JSON.parse(String(call?.options?.body));
      return body.dashcards[0].visualization_settings;
    }

    it("restores the pre-edit click behavior", async () => {
      expect(await getSavedVisualizationSettings(validClickBehavior)).toEqual({
        click_behavior: validClickBehavior,
        other: "setting",
      });
    });

    it("removes the click behavior when there was none before editing", async () => {
      expect(await getSavedVisualizationSettings()).toEqual({
        other: "setting",
      });
    });
  });
});
