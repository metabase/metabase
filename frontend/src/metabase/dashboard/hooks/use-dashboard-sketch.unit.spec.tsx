import {
  createMockDashboardState,
  createMockStoreDashboard,
} from "__support__/state";
import { renderHookWithProviders } from "__support__/ui";
import { EMBEDDING_SDK_CONFIG } from "metabase/embedding-sdk/config";
import type {
  DashboardCard,
  DashboardId,
  Parameter,
  User,
} from "metabase-types/api";
import {
  createMockCard,
  createMockDashboardCard,
  createMockParameter,
  createMockUser,
} from "metabase-types/api/mocks";

import { useDashboardSketch } from "./use-dashboard-sketch";

const DASHBOARD_ID = 1;
const USER = createMockUser({ id: 1 });

type SessionDashboard = {
  id?: DashboardId;
  name: string;
  dashcards: DashboardCard[];
  parameters?: Parameter[];
};

interface SetupOpts {
  /** The dashboard as it has loaded since the page did, if it has. */
  sessionDashboard?: SessionDashboard;
  dashboardId?: DashboardId | null;
  currentUser?: User | null;
}

const setup = ({
  sessionDashboard,
  dashboardId = DASHBOARD_ID,
  currentUser = USER,
}: SetupOpts = {}) => {
  const dashboards = sessionDashboard
    ? [
        createMockStoreDashboard({
          id: sessionDashboard.id ?? DASHBOARD_ID,
          name: sessionDashboard.name,
          dashcards: sessionDashboard.dashcards.map(({ id }) => id),
          parameters: sessionDashboard.parameters,
        }),
      ]
    : [];
  const dashcards = sessionDashboard?.dashcards ?? [];

  return renderHookWithProviders(() => useDashboardSketch(dashboardId), {
    storeInitialState: {
      currentUser,
      dashboard: createMockDashboardState({
        dashboards: Object.fromEntries(
          dashboards.map((dashboard) => [dashboard.id, dashboard]),
        ),
        dashcards: Object.fromEntries(
          dashcards.map((dashcard) => [dashcard.id, dashcard]),
        ),
      }),
    },
  });
};

const SALES: SessionDashboard = {
  name: "Sales",
  dashcards: [
    createMockDashboardCard({
      id: 10,
      col: 0,
      size_x: 12,
      card: createMockCard({ name: "Orders", display: "bar" }),
    }),
    createMockDashboardCard({
      id: 11,
      col: 12,
      size_x: 12,
      card: createMockCard({ name: "Revenue", display: "line" }),
    }),
  ],
};

// The same dashboard after someone renamed it and removed a card
const SALES_EDITED: SessionDashboard = {
  name: "Sales overview",
  dashcards: [
    createMockDashboardCard({
      id: 10,
      col: 0,
      size_x: 24,
      card: createMockCard({ name: "Orders", display: "bar" }),
    }),
  ],
};

const SALES_SKETCH = {
  title: "Xxxxx",
  cards: [
    expect.objectContaining({ col: 0, size_x: 12, display: "bar" }),
    expect.objectContaining({ col: 12, size_x: 12, display: "line" }),
  ],
};

const SALES_EDITED_SKETCH = {
  title: "Xxxxx xxxxxxxx",
  cards: [expect.objectContaining({ col: 0, size_x: 24, display: "bar" })],
};

/** Opens the dashboard and remembers it, as a visit to it does. */
function visit(opts: SetupOpts) {
  const { result, unmount } = setup(opts);
  result.current.rememberSketch();
  unmount();
}

describe("useDashboardSketch", () => {
  beforeEach(() => {
    window.localStorage.clear();
  });

  afterEach(() => {
    EMBEDDING_SDK_CONFIG.isEmbeddingSdk = false;
    window.localStorage.clear();
  });

  it("has no layout for a dashboard this user has never opened", () => {
    const { result } = setup();

    expect(result.current.sketch).toBeNull();
  });

  it("has no layout while there's no dashboard to load", () => {
    visit({ sessionDashboard: SALES });

    const { result } = setup({ dashboardId: null });

    expect(result.current.sketch).toBeNull();
  });

  it("returns the layout of a dashboard opened earlier in this session", () => {
    const { result } = setup({ sessionDashboard: SALES });

    expect(result.current.sketch).toMatchObject(SALES_SKETCH);
  });

  it("returns on a fresh page load the layout remembered on the last visit", () => {
    const { result: firstVisit, unmount } = setup({ sessionDashboard: SALES });
    const rememberedSketch = firstVisit.current.sketch;
    firstVisit.current.rememberSketch();
    unmount();

    const { result } = setup();

    expect(result.current.sketch).toMatchObject(SALES_SKETCH);
    expect(result.current.sketch).toEqual(rememberedSketch);
  });

  it("doesn't remember filter slugs, which are made from the filters' names", () => {
    const parameter = createMockParameter({
      id: "state-filter",
      slug: "customer_state",
      name: "Customer State",
    });
    visit({ sessionDashboard: { ...SALES, parameters: [parameter] } });

    const { result } = setup();

    expect(result.current.sketch?.parameters).toEqual([
      { id: "state-filter", name: "Xxxxxxxx Xxxxx" },
    ]);
  });

  it("remembers nothing until asked to", () => {
    setup({ sessionDashboard: SALES }).unmount();

    const { result } = setup();

    expect(result.current.sketch).toBeNull();
  });

  it("prefers this session's layout to the one remembered from an earlier visit", () => {
    visit({ sessionDashboard: SALES });

    const { result } = setup({ sessionDashboard: SALES_EDITED });

    expect(result.current.sketch).toMatchObject(SALES_EDITED_SKETCH);
  });

  it("replaces what it remembered when the dashboard is remembered anew", () => {
    visit({ sessionDashboard: SALES });
    visit({ sessionDashboard: SALES_EDITED });

    const { result } = setup();

    expect(result.current.sketch).toMatchObject(SALES_EDITED_SKETCH);
  });

  it("keeps what it remembered when asked to remember a dashboard that hasn't loaded", () => {
    visit({ sessionDashboard: SALES });
    visit({});

    const { result } = setup();

    expect(result.current.sketch).toMatchObject(SALES_SKETCH);
  });

  it("keeps each dashboard's layout apart", () => {
    visit({ sessionDashboard: SALES });
    visit({ sessionDashboard: { ...SALES_EDITED, id: 2 }, dashboardId: 2 });

    expect(setup({ dashboardId: 1 }).result.current.sketch).toMatchObject(
      SALES_SKETCH,
    );
    expect(setup({ dashboardId: 2 }).result.current.sketch).toMatchObject(
      SALES_EDITED_SKETCH,
    );
    expect(setup({ dashboardId: 3 }).result.current.sketch).toBeNull();
  });

  it("doesn't show one user the layout another user remembered", () => {
    visit({ sessionDashboard: SALES });

    const { result } = setup({ currentUser: createMockUser({ id: 2 }) });

    expect(result.current.sketch).toBeNull();
  });

  describe("without a signed-in user", () => {
    it("still returns this session's layout", () => {
      const { result } = setup({ sessionDashboard: SALES, currentUser: null });

      expect(result.current.sketch).toMatchObject(SALES_SKETCH);
    });

    it("remembers nothing", () => {
      visit({ sessionDashboard: SALES, currentUser: null });

      expect(setup({ currentUser: null }).result.current.sketch).toBeNull();
      expect(setup().result.current.sketch).toBeNull();
      expect(window.localStorage).toHaveLength(0);
    });

    it("doesn't return what a signed-in user remembered", () => {
      visit({ sessionDashboard: SALES });

      const { result } = setup({ currentUser: null });

      expect(result.current.sketch).toBeNull();
    });
  });

  describe("inside the embedding SDK", () => {
    beforeEach(() => {
      EMBEDDING_SDK_CONFIG.isEmbeddingSdk = true;
    });

    it("still returns this session's layout", () => {
      const { result } = setup({ sessionDashboard: SALES });

      expect(result.current.sketch).toMatchObject(SALES_SKETCH);
    });

    it("remembers nothing in the host app's storage", () => {
      visit({ sessionDashboard: SALES });

      expect(setup().result.current.sketch).toBeNull();
      expect(window.localStorage).toHaveLength(0);
    });
  });
});
