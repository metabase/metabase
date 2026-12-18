import { produce } from "immer";

import {
  createMockDashboardState,
  createMockSettingsState,
  createMockState,
  createMockStoreDashboard,
} from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import {
  getClickBehaviorSidebarDashcard,
  getDashboardComplete,
  getDashboardHeaderParameters,
  getDashboardSketchTabId,
  getEditingParameterId,
  getIsEditingParameter,
  getIsSharing,
  getLastSeenDashboard,
  getLastSeenDashboardSketch,
  getParameters,
  getQuestionByCard,
  getSelectedTabId,
  getShowAddQuestionSidebar,
  getSidebar,
} from "metabase/dashboard/selectors";
import type { State } from "metabase/redux/store";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type { Card, DashboardParameterMapping } from "metabase-types/api";
import {
  createMockCard,
  createMockDashboard,
  createMockDashboardCard,
  createMockDashboardTab,
  createMockDatabase,
  createMockField,
  createMockHeadingDashboardCard,
  createMockParameter,
  createMockParameterMapping,
  createMockTable,
} from "metabase-types/api/mocks";

import { SIDEBAR_NAME } from "./constants";

const ORDERS_QUERY = Lib.toJsQuery(
  Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
);

const STATE = createMockState({
  dashboard: createMockDashboardState({
    dashboardId: 0,
    dashboards: {
      0: createMockStoreDashboard({
        id: 0,
        dashcards: [0, 1, 2],
        parameters: [],
      }),
    },
    dashcards: {
      0: createMockDashboardCard({
        card: createMockCard({
          id: 0,
          dataset_query: Lib.toJsQuery(
            Lib.createTestNativeQuery(SAMPLE_PROVIDER, {
              query: "",
              templateTags: {
                foo: {
                  id: "foo",
                  type: "text",
                  name: "foo",
                  "display-name": "foo",
                },
              },
            }),
          ),
        }),
        parameter_mappings: [],
      }),
      1: createMockDashboardCard({
        card: createMockCard({
          id: 1,
          dataset_query: ORDERS_QUERY,
        }),
        parameter_mappings: [],
      }),
      2: createMockHeadingDashboardCard(),
    },
    editingDashboard: createMockDashboard({ id: 0 }),
    sidebar: { props: {} },
  }),
  entities: createMockEntitiesState({
    fields: [createMockField({ id: 1 }), createMockField({ id: 2 })],
  }),
  settings: createMockSettingsState(),
});

const PARAMETER = createMockParameter({ id: "1", type: "string/=" });

const withParameter = (
  state: State,
  mappings: Array<{ dashcardId: number; mapping: DashboardParameterMapping }>,
) =>
  produce(state, (draft) => {
    draft.dashboard.dashboards[0].parameters = [PARAMETER];
    mappings.forEach(({ dashcardId, mapping }) => {
      draft.dashboard.dashcards[dashcardId].parameter_mappings = [mapping];
    });
  });

const createMapping = (
  card_id: number,
  target: DashboardParameterMapping["target"],
) => createMockParameterMapping({ card_id, parameter_id: "1", target });

describe("dashboard/selectors", () => {
  describe("getParameters", () => {
    it("should work with no parameters", () => {
      expect(getParameters(STATE)).toEqual([]);
    });

    it("should return a parameter", () => {
      const parameter = createMockParameter({ id: "1", type: "temporal-unit" });
      const state = produce(STATE, (draft) => {
        draft.dashboard.dashboards[0].parameters = [parameter];
      });
      expect(getParameters(state)).toEqual([parameter]);
    });

    it("should return a FieldFilterUiParameter mapped to a variable template tag", () => {
      const state = withParameter(STATE, [
        {
          dashcardId: 0,
          mapping: createMapping(0, ["variable", ["template-tag", "foo"]]),
        },
      ]);

      expect(getParameters(state)).toEqual([
        {
          ...PARAMETER,
          hasVariableTemplateTagTarget: true,
          fields: [],
        },
      ]);
    });

    it("should return a FieldFilterUiParameter mapped to a field", () => {
      const state = withParameter(STATE, [
        {
          dashcardId: 0,
          mapping: createMapping(0, ["dimension", ["field", 1, null]]),
        },
      ]);

      expect(getParameters(state)).toEqual([
        {
          ...PARAMETER,
          hasVariableTemplateTagTarget: false,
          fields: [expect.objectContaining({ id: 1 })],
        },
      ]);
    });

    it("should return a FieldFilterUiParameter with two mappings to the same field", () => {
      const state = withParameter(STATE, [
        {
          dashcardId: 0,
          mapping: createMapping(0, ["dimension", ["field", 1, null]]),
        },
        {
          dashcardId: 1,
          mapping: createMapping(1, ["dimension", ["field", 1, null]]),
        },
      ]);

      expect(getParameters(state)).toEqual([
        {
          ...PARAMETER,
          hasVariableTemplateTagTarget: false,
          fields: [expect.objectContaining({ id: 1 })],
        },
      ]);
    });

    it("should return a FieldFilterUiParameter that has mappings to a field and a template tag variable", () => {
      const state = withParameter(STATE, [
        {
          dashcardId: 0,
          mapping: createMapping(0, ["dimension", ["field", 1, null]]),
        },
        {
          dashcardId: 1,
          mapping: createMapping(1, ["variable", ["template-tag", "foo"]]),
        },
      ]);

      expect(getParameters(state)).toEqual([
        {
          ...PARAMETER,
          hasVariableTemplateTagTarget: true,
          fields: [expect.objectContaining({ id: 1 })],
        },
      ]);
    });

    it("should return a FieldFilterUiParameter with two mappings to two different fields", () => {
      const state = withParameter(STATE, [
        {
          dashcardId: 0,
          mapping: createMapping(0, ["dimension", ["field", 1, null]]),
        },
        {
          dashcardId: 1,
          mapping: createMapping(1, ["dimension", ["field", 2, null]]),
        },
      ]);

      expect(getParameters(state)).toEqual([
        {
          ...PARAMETER,
          hasVariableTemplateTagTarget: false,
          fields: [
            expect.objectContaining({ id: 1 }),
            expect.objectContaining({ id: 2 }),
          ],
        },
      ]);
    });
  });

  describe("getDashboardHeaderParameters", () => {
    it("should ignore dashcards that don't belong to the current dashboard", () => {
      const parameterId = "_parameterId_";
      const state = {
        ...STATE,
        dashboard: {
          ...STATE.dashboard,
          dashboards: {
            0: {
              ...STATE.dashboard.dashboards[0],
              dashcards: [1],
              parameters: [createMockParameter({ id: parameterId })],
            },
          },
          dashcards: {
            0: {
              ...STATE.dashboard.dashcards[0],
              inline_parameters: [parameterId],
              dashboard_id: 1,
            },
            1: {
              ...STATE.dashboard.dashcards[1],
              dashboard_id: 0,
            },
          },
        },
      };
      const headerParameters = getDashboardHeaderParameters(state);
      expect(headerParameters).toHaveLength(1);
      expect(headerParameters[0].id).toBe(parameterId);
    });
  });

  describe("getSidebar", () => {
    it("should return the sidebar property", () => {
      expect(getSidebar(STATE)).toBe(STATE.dashboard.sidebar);
    });
  });

  describe("getShowAddQuestionSidebar", () => {
    it("should return false when sidebar is not set to the add question sidebar", () => {
      expect(getShowAddQuestionSidebar(STATE)).toBe(false);
    });

    it("should return true when the sidebar is set to the add question sidebar", () => {
      const state = {
        ...STATE,
        dashboard: {
          ...STATE.dashboard,
          sidebar: {
            name: SIDEBAR_NAME.addQuestion,
            props: {},
          },
        },
      };

      expect(getShowAddQuestionSidebar(state)).toBe(true);
    });
  });

  describe("getIsSharing", () => {
    it("should return false when dashboard is not shared", () => {
      expect(getIsSharing(STATE)).toBe(false);
    });

    it("should return true when dashboard is shared", () => {
      const state = {
        ...STATE,
        dashboard: {
          ...STATE.dashboard,
          sidebar: {
            name: SIDEBAR_NAME.sharing,
            props: {},
          },
        },
      };

      expect(getIsSharing(state)).toBe(true);
    });
  });

  describe("getEditingParameterId", () => {
    it("should return null when the edit parameter sidebar is not open", () => {
      expect(getEditingParameterId(STATE)).toBe(null);
    });

    it("should return the editing parameter id", () => {
      const state = {
        ...STATE,
        dashboard: {
          ...STATE.dashboard,
          sidebar: {
            name: SIDEBAR_NAME.editParameter,
            props: { parameterId: 1 },
          },
        },
      };

      expect(getEditingParameterId(state)).toBe(1);
    });
  });

  describe("getIsEditingParameterId", () => {
    it("should return false when the edit parameter sidebar is not open", () => {
      expect(getIsEditingParameter(STATE)).toBe(false);
    });

    it("should return false when the edit parameter sidebar is open but there is no set parameterId", () => {
      const state = {
        ...STATE,
        dashboard: {
          ...STATE.dashboard,
          sidebar: {
            name: SIDEBAR_NAME.editParameter,
            props: {},
          },
        },
      };

      expect(getIsEditingParameter(state)).toBe(false);
    });

    it("should return true when the edit parameter sidebar is open and there is a set parameterId", () => {
      const state = {
        ...STATE,
        dashboard: {
          ...STATE.dashboard,
          sidebar: {
            name: SIDEBAR_NAME.editParameter,
            props: {
              parameterId: 0,
            },
          },
        },
      };

      expect(getIsEditingParameter(state)).toBe(true);
    });
  });

  describe("getClickBehaviorSidebarDashcard", () => {
    it("should return null when the click behavior sidebar is not open", () => {
      expect(getClickBehaviorSidebarDashcard(STATE)).toBe(null);
    });

    it("should return the dashboard associated with the given set dashcardId if the click behavior sidebar is open", () => {
      const state = {
        ...STATE,
        dashboard: {
          ...STATE.dashboard,
          sidebar: {
            name: SIDEBAR_NAME.clickBehavior,
            props: {
              dashcardId: 1,
            },
          },
        },
      };

      expect(getClickBehaviorSidebarDashcard(state)).toEqual(
        state.dashboard.dashcards[1],
      );
    });
  });

  describe("getDashboardComplete", () => {
    const multiCardState: State = {
      ...STATE,
      dashboard: {
        ...STATE.dashboard,
        dashboards: {
          0: { ...STATE.dashboard.dashboards[0], dashcards: [0, 1, 2] },
        },
        dashcards: {
          ...STATE.dashboard.dashcards,
          2: createMockDashboardCard({
            id: 2,
            card: createMockCard({
              id: 2,
              dataset_query: ORDERS_QUERY,
            }),
            parameter_mappings: [],
          }),
        },
      },
    };

    const setup = (positions: Array<{ row: number; col: number }>) =>
      produce(multiCardState, (draft) => {
        positions.forEach((position, index) => {
          draft.dashboard.dashcards[index].row = position.row;
          draft.dashboard.dashcards[index].col = position.col;
        });
      });

    it("should filter out removed dashcards", () => {
      const state: State = produce(multiCardState, (draft) => {
        draft.dashboard.dashcards[0].isRemoved = true;
        draft.dashboard.dashcards[2].isRemoved = true;
      });

      const dashboardComplete = getDashboardComplete(state);
      expect(dashboardComplete?.dashcards).toEqual([
        multiCardState.dashboard.dashcards[1],
      ]);
    });

    it("should sort cards based on their positions top to bottom", () => {
      const state: State = setup([
        { row: 2, col: 0 },
        { row: 1, col: 1 },
        { row: 0, col: 2 },
      ]);

      const cards = getDashboardComplete(state)?.dashcards ?? [];

      expect(cards[2].card.id).toBe(0);
      expect(cards[1].card.id).toBe(1);
      expect(cards[0].card.id).toBe(2);
    });

    it("should sort cards based on their positions left to right when on the same row", () => {
      const state: State = setup([
        { row: 0, col: 2 },
        { row: 0, col: 1 },
        { row: 0, col: 0 },
      ]);

      const cards = getDashboardComplete(state)?.dashcards ?? [];

      expect(cards[2].card.id).toBe(0);
      expect(cards[1].card.id).toBe(1);
      expect(cards[0].card.id).toBe(2);
    });
  });
});

describe("getSelectedTabId", () => {
  const DASHBOARD_ID = 1;

  const createTabbedState = (siteUrl: string) =>
    createMockState({
      dashboard: createMockDashboardState({
        dashboardId: DASHBOARD_ID,
        selectedTabId: null,
        dashboards: {
          [DASHBOARD_ID]: createMockStoreDashboard({
            id: DASHBOARD_ID,
            tabs: [
              createMockDashboardTab({ id: 1 }),
              createMockDashboardTab({ id: 2 }),
            ],
          }),
        },
      }),
      settings: createMockSettingsState({ "site-url": siteUrl }),
    });

  afterEach(() => {
    window.history.replaceState({}, "", "/");
  });

  it("initializes from the tab query param", () => {
    window.history.replaceState({}, "", "/dashboard/1?tab=2-second-tab");

    const state = createTabbedState("http://localhost:3000");

    expect(getSelectedTabId(state)).toBe(2);
  });

  it("initializes from the tab query param on a subpath deployment (metabase#76946)", () => {
    window.history.replaceState(
      {},
      "",
      "/metabase/dashboard/1?tab=2-second-tab",
    );

    const state = createTabbedState("http://localhost:3000/metabase");

    expect(getSelectedTabId(state)).toBe(2);
  });

  it("falls back to the first tab while navigating to another dashboard", () => {
    window.history.replaceState({}, "", "/dashboard/999?tab=2-second-tab");

    const state = createTabbedState("http://localhost:3000");

    expect(getSelectedTabId(state)).toBe(1);
  });
});

describe("getQuestionByCard", () => {
  function makeState(cards: Card[]): State {
    const table = createMockTable({
      id: 1,
      db_id: 1,
      fields: [createMockField({ id: 1, table_id: 1 })],
    });

    return createMockState({
      settings: createMockSettingsState(),
      entities: createMockEntitiesState({
        databases: [createMockDatabase({ id: 1, tables: [table] })],
        tables: [table],
        questions: cards,
      }),
    });
  }

  it("returns the identical Question for the same card and state", () => {
    const card = createMockCard({ id: 1 });
    const state = makeState([card]);

    // connect() shallow-compares mapped props, so a fresh Question here would
    // re-render DashCardCardParameterMapper on every store change.
    expect(getQuestionByCard(state, { card })).toBe(
      getQuestionByCard(state, { card }),
    );
  });

  it("holds an entry per card rather than only the most recent one", () => {
    const cards = [1, 2, 3].map((id) => createMockCard({ id }));
    const state = makeState(cards);

    const first = cards.map((card) => getQuestionByCard(state, { card }));
    // Reading the other cards in between must not evict the first. A one-entry
    // cache would recompute here and re-render every mapped dashcard.
    const second = cards.map((card) => getQuestionByCard(state, { card }));

    first.forEach((question, index) => {
      expect(question).toBe(second[index]);
    });
  });

  // getLastSeenDashboard and the sketch selectors read the layout from the
  // in-memory Redux cache by id, as during a (re)fetch, when the active
  // dashboard id is reset

  describe("getLastSeenDashboard", () => {
    const STATE = createMockState({
      dashboard: createMockDashboardState({
        dashboardId: null,
        dashboards: { 5: createMockStoreDashboard({ id: 5 }) },
      }),
    });

    it("returns the dashboard from the cache even when the active dashboard id is reset", () => {
      expect(getLastSeenDashboard(STATE, 5)).toMatchObject({ id: 5 });
    });

    it("returns nothing for a dashboard that isn't cached", () => {
      expect(getLastSeenDashboard(STATE, 999)).toBeUndefined();
      expect(getLastSeenDashboard(STATE, null)).toBeUndefined();
    });
  });

  describe("getLastSeenDashboardSketch", () => {
    const STATE = createMockState({
      dashboard: createMockDashboardState({
        dashboardId: null,
        dashboards: {
          5: createMockStoreDashboard({
            id: 5,
            width: "full",
            dashcards: [10, 11, 12],
            parameters: [
              createMockParameter({ id: "a" }),
              createMockParameter({ id: "b" }),
            ],
            tabs: [
              createMockDashboardTab({ id: 100 }),
              { ...createMockDashboardTab({ id: 200 }), isRemoved: true },
            ],
          }),
        },
        dashcards: {
          10: createMockDashboardCard({
            id: 10,
            dashboard_tab_id: 100,
            inline_parameters: ["b"],
          }),
          11: createMockDashboardCard({ id: 11, dashboard_tab_id: 100 }),
          12: {
            ...createMockDashboardCard({ id: 12, dashboard_tab_id: 100 }),
            isRemoved: true,
          },
        },
      }),
    });

    it("sketches the cached dashboard even when the active dashboard id is reset", () => {
      const sketch = getLastSeenDashboardSketch(STATE, 5);

      expect(sketch?.isFixedWidth).toBe(false);
      expect(sketch?.cards).toHaveLength(2);
    });

    it("leaves out removed tabs and cards", () => {
      const sketch = getLastSeenDashboardSketch(STATE, 5);

      expect(sketch?.tabs.map(({ id }) => id)).toEqual([100]);
      expect(sketch?.cards).toHaveLength(2);
    });

    it("leaves out filters that sit inline on a card", () => {
      const sketch = getLastSeenDashboardSketch(STATE, 5);

      expect(sketch?.parameters.map(({ id }) => id)).toEqual(["a"]);
    });

    it("has no sketch for a dashboard that isn't cached", () => {
      expect(getLastSeenDashboardSketch(STATE, 999)).toBeNull();
      expect(getLastSeenDashboardSketch(STATE, null)).toBeNull();
    });
  });

  describe("getDashboardSketchTabId", () => {
    const SKETCH = {
      title: "Xxxxx",
      isFixedWidth: true,
      hasLastEditInfo: true,
      tabs: [
        { id: 100, name: "Xxx" },
        { id: 200, name: "Xxx" },
      ],
      parameters: [],
      cards: [],
    };

    afterEach(() => {
      window.history.replaceState({}, "", "/");
    });

    it("picks the first tab by default", () => {
      window.history.replaceState({}, "", "/dashboard/5");

      expect(getDashboardSketchTabId(createMockState(), 5, SKETCH)).toBe(100);
    });

    it("picks the tab the URL lands on", () => {
      window.history.replaceState({}, "", "/dashboard/5?tab=200");

      expect(getDashboardSketchTabId(createMockState(), 5, SKETCH)).toBe(200);
    });

    it("ignores a tab in the URL the dashboard doesn't have", () => {
      window.history.replaceState({}, "", "/dashboard/5?tab=999");

      expect(getDashboardSketchTabId(createMockState(), 5, SKETCH)).toBe(100);
    });

    it("has no tab for a dashboard without tabs", () => {
      expect(
        getDashboardSketchTabId(createMockState(), 5, { ...SKETCH, tabs: [] }),
      ).toBeNull();
    });
  });
});
