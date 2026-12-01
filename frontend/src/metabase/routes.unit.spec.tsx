import { act, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import type * as ReactModule from "react";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupActionByEntityIdEndpoint,
  setupCardByEntityIdEndpoints,
  setupCollectionByEntityIdEndpoint,
  setupCurrentUserEndpoint,
  setupDashboardByEntityIdEndpoint,
  setupDashboardByEntityIdNotFoundEndpoint,
  setupDashboardQuestionCandidatesEndpoint,
  setupDocumentByEntityIdEndpoint,
  setupDocumentEndpoints,
  setupDocumentErrorEndpoint,
  setupGetTransformByEntityIdEndpoint,
  setupGetTransformTestByEntityIdEndpoint,
  setupMeasureByEntityIdEndpoint,
  setupNativeQuerySnippetByEntityIdEndpoint,
  setupSegmentByEntityIdEndpoint,
  setupTableQueryMetadataEndpoint,
  setupTableQueryMetadataEndpointError,
  setupTimelineByEntityIdEndpoint,
  setupTimelineEndpoint,
  setupTimelineEndpointError,
  setupTimelineEventByEntityIdEndpoint,
  setupUserKeyValueEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { renderRoutes, renderWithProviders, screen } from "__support__/ui";
import { setup as setupAccountPassword } from "metabase/account/password/containers/UserPasswordApp/tests/setup";
import {
  actionApi,
  cardApi,
  collectionApi,
  dashboardApi,
  measureApi,
  segmentApi,
  snippetApi,
  timelineApi,
  timelineEventApi,
  transformApi,
  useGetDocumentQuery,
} from "metabase/api";
import { getUser } from "metabase/current-user";
import type * as DashboardSelectors from "metabase/dashboard/selectors";
import { PLUGIN_AUDIT, reinitialize } from "metabase/plugins";
import type * as Redux from "metabase/redux";
import { Route, useParams } from "metabase/router";
import { defer } from "metabase/utils/promise";
import type {
  CardType,
  Document,
  Table,
  Timeline,
  User,
} from "metabase-types/api";
import {
  createMockCard,
  createMockCollection,
  createMockDashboard,
  createMockDashboardCard,
  createMockDashboardTab,
  createMockDocument,
  createMockMeasure,
  createMockNativeQuerySnippet,
  createMockQueryAction,
  createMockSegment,
  createMockTable,
  createMockTimeline,
  createMockTimelineEvent,
  createMockTokenFeatures,
  createMockTransform,
  createMockTransformTest,
  createMockUser,
} from "metabase-types/api/mocks";
import { createMockEntityId } from "metabase-types/api/mocks/entity-id";

import { LegacyBrowseRedirect, getRoutes } from "./routes";
import { getEntityIdRoutes } from "./routes-stable-id-aware";

function setupLegacyBrowseRedirect(initialRoute: string) {
  setupCurrentUserEndpoint(createMockUser());

  const { router } = renderWithProviders(
    <Route path="browse">
      <Route path="databases/:slug" element={<div>browse databases</div>} />
      <Route path=":dbIdAndSlug" element={<LegacyBrowseRedirect />} />
    </Route>,
    { withRouter: true, initialRoute },
  );

  return router;
}

describe("LegacyBrowseRedirect", () => {
  it("redirects a v48-era /browse/<dbId>-<slug> url onto /browse/databases", async () => {
    const router = setupLegacyBrowseRedirect("/browse/5-orders");

    await waitFor(() =>
      expect(router?.location.pathname).toBe("/browse/databases/5-orders"),
    );
    expect(screen.getByText("browse databases")).toBeInTheDocument();
  });

  it("does not redirect a segment without the legacy hyphenated shape", async () => {
    const router = setupLegacyBrowseRedirect("/browse/orders");

    expect(router?.location.pathname).toBe("/browse/orders");
  });
});

jest.mock("metabase/AppComponent", () => {
  const { Outlet } = jest.requireActual("metabase/router");
  return {
    __esModule: true,
    App: () => <Outlet />,
  };
});

jest.mock("metabase/common/components/NotFoundFallbackPage", () => ({
  NotFoundFallbackPage: () => null,
}));

let mockRenderMonitorOutlet = false;

jest.mock("metabase/monitor/components/MonitorLayout", () => {
  const { Outlet } = jest.requireActual("metabase/router");
  return {
    MonitorLayout: () => (mockRenderMonitorOutlet ? <Outlet /> : null),
  };
});

jest.mock("metabase/collections/components/CollectionLanding", () => {
  const { Outlet } = jest.requireActual("metabase/router");
  return { __esModule: true, default: () => <Outlet /> };
});

jest.mock("metabase/dashboard/containers/DashboardApp/DashboardApp", () => {
  const { useState } = jest.requireActual<typeof ReactModule>("react");
  const { useSelector } = jest.requireActual<typeof Redux>("metabase/redux");
  const { getPrefetchedDashboard } = jest.requireActual<
    typeof DashboardSelectors
  >("metabase/dashboard/selectors");

  return {
    /** Names the dashboard that was handed over when the page first rendered, which is the one the real page loads. */
    DashboardApp: () => {
      const prefetchedDashboard = useSelector(getPrefetchedDashboard);
      const [handedOverDashboard] = useState(prefetchedDashboard);

      return (
        <>
          <div>dashboard app</div>
          {handedOverDashboard && (
            <div>handed over: {handedOverDashboard.name}</div>
          )}
        </>
      );
    },
  };
});

let mockRenderRealQueryBuilder = false;

jest.mock("metabase/query_builder/containers/QueryBuilder", () => ({
  QueryBuilder: () => {
    if (mockRenderRealQueryBuilder) {
      const { QueryBuilder } = jest.requireActual(
        "metabase/query_builder/containers/QueryBuilder",
      );
      return <QueryBuilder />;
    }
    return <div>query builder</div>;
  },
}));

function setupAppRoutes({
  initialRoute,
  user = createMockUser({ is_superuser: true }),
}: {
  initialRoute: string;
  user?: ReturnType<typeof createMockUser>;
}) {
  const { router, store } = renderRoutes(getRoutes, {
    initialRoute,
    storeInitialState: { currentUser: user },
  });
  return { router, store };
}

describe("application routes", () => {
  afterEach(() => {
    mockRenderMonitorOutlet = false;
    reinitialize();
  });

  describe("legacy Admin Tools redirects", () => {
    it.each([
      ["/admin/tools/tasks", "/monitor/tasks"],
      ["/admin/tools/tasks/list", "/monitor/tasks/list"],
      ["/admin/tools/tasks/list/42", "/monitor/tasks/list/42"],
      ["/admin/tools/tasks/runs", "/monitor/tasks/runs"],
      ["/admin/tools/tasks/runs/7", "/monitor/tasks/runs/7"],
      ["/admin/tools/jobs", "/monitor/jobs"],
      ["/admin/tools/jobs/sync", "/monitor/jobs/sync"],
      ["/admin/tools/logs", "/monitor/logs"],
      ["/admin/tools/logs/levels", "/monitor/logs/levels"],
      ["/admin/tools/errors", "/monitor/errors"],
      ["/admin/tools/model-caching", "/monitor/model-persistence-log"],
      ["/admin/tools/model-caching/9", "/monitor/model-persistence-log/9"],
      ["/admin/tools/notifications", "/monitor/notifications"],
      ["/admin/tools/notifications/13", "/monitor/notifications/13"],
    ])("redirects %s to %s", async (initialRoute, expectedPathname) => {
      const { router } = setupAppRoutes({ initialRoute });

      await waitFor(() => {
        expect(router?.location.pathname).toBe(expectedPathname);
      });
    });

    it("redirects the legacy Admin Tools index to the Monitor index", async () => {
      const { router } = setupAppRoutes({ initialRoute: "/admin/tools" });

      await waitFor(() => {
        expect(router?.location.pathname).toBe("/monitor");
      });
    });
  });

  describe("legacy AI Auditing redirects", () => {
    it.each([
      ["/admin/metabot/usage-auditing", "/monitor/ai-auditing/usage"],
      [
        "/admin/metabot/usage-auditing/conversations",
        "/monitor/ai-auditing/conversations",
      ],
      [
        "/admin/metabot/usage-auditing/conversations/42",
        "/monitor/ai-auditing/conversations/42",
      ],
      ["/admin/metabot/usage-auditing/mcp", "/monitor/ai-auditing/mcp"],
      ["/admin/metabot/usage-auditing/cli", "/monitor/ai-auditing/cli"],
    ])("redirects %s to %s", async (initialRoute, expectedPathname) => {
      const { router } = setupAppRoutes({ initialRoute });

      await waitFor(() => {
        expect(router?.location.pathname).toBe(expectedPathname);
      });
    });

    it("applies the AI Auditing guard after redirecting", async () => {
      mockRenderMonitorOutlet = true;
      PLUGIN_AUDIT.isAiAuditingEnabled = true;
      PLUGIN_AUDIT.getAiAuditingRoutes = () => (
        <Route path="usage" element={<div>AI Auditing</div>} />
      );

      const { router } = setupAppRoutes({
        initialRoute: "/admin/metabot/usage-auditing",
        user: createMockUser({ is_data_analyst: true }),
      });

      await waitFor(() => {
        expect(router?.location.pathname).toBe("/unauthorized");
      });
    });
  });
});

describe("disconnecting Slack with application routes", () => {
  afterEach(reinitialize);

  it.each([200, 401])(
    "should confirm Disconnect after leaving the page when the refresh returns %s",
    async (currentUserStatus) => {
      const user = createMockUser({
        sso_source: "slack",
        slack_account_status: "active",
      });
      const expectedPathname =
        currentUserStatus === 401 ? "/auth/login" : "/account/profile";
      const expectedUser =
        currentUserStatus === 401
          ? null
          : { ...user, slack_account_status: null };
      const response = defer<{ status: number }>();
      fetchMock.delete(
        `path:/api/user/${user.id}/slack`,
        () => response.promise,
      );
      const { router, store, disconnect } = setupAccountPassword({
        user,
        currentUserStatus,
        routes: getRoutes,
      });

      await disconnect();
      await userEvent.click(
        await screen.findByRole("tab", { name: "Profile" }),
      );
      await waitFor(() =>
        expect(router?.location.pathname).toBe("/account/profile"),
      );

      await act(async () => response.resolve({ status: 204 }));

      expect(
        await screen.findByText("Your Slack account has been disconnected."),
      ).toBeInTheDocument();
      await waitFor(() =>
        expect(router?.location.pathname).toBe(expectedPathname),
      );
      expect(getUser(store.getState())).toEqual(expectedUser);
    },
  );

  it("should stay on the chosen page when the refresh finishes after leaving Authentication", async () => {
    const user = createMockUser({
      sso_source: "google",
      slack_account_status: "active",
    });
    const response = defer<User>();
    fetchMock.get("path:/api/user/current", () => response.promise, {
      name: "current-user-refresh",
    });
    fetchMock.get("path:/api/pulse", []);
    fetchMock.get("path:/api/notification", []);
    const { router, disconnect } = setupAccountPassword({
      user,
      hasAuthPlugin: true,
      tokenFeatures: { disable_password_login: true },
      routes: getRoutes,
    });

    await disconnect();
    await waitFor(() =>
      expect(fetchMock.callHistory.called("current-user-refresh")).toBe(true),
    );
    await userEvent.click(
      await screen.findByRole("tab", { name: "Notifications" }),
    );
    await waitFor(() =>
      expect(router?.location.pathname).toBe("/account/notifications"),
    );

    await act(async () =>
      response.resolve({ ...user, slack_account_status: null }),
    );

    expect(
      await screen.findByText("Your Slack account has been disconnected."),
    ).toBeInTheDocument();
    expect(router?.location.pathname).toBe("/account/notifications");
  });

  it("should clear the cached user and render sign in when the Slack session ends", async () => {
    const { router, store, disconnect } = setupAccountPassword({
      user: createMockUser({
        sso_source: "slack",
        slack_account_status: "active",
      }),
      currentUserStatus: 401,
      routes: getRoutes,
    });
    const visited: string[] = [];
    router?.onLocationChange((location) => visited.push(location.pathname));

    await disconnect();

    expect(await screen.findByText(/Sign in to/)).toBeInTheDocument();
    expect(router?.location.pathname).toBe("/auth/login");
    expect(getUser(store.getState())).toBeNull();
    expect(visited).not.toContain("/");
    expect(screen.queryByText("Slack")).not.toBeInTheDocument();
  });

  it("should replace the empty Authentication page in browser history", async () => {
    const { router, disconnect } = setupAccountPassword({
      user: createMockUser({
        sso_source: "google",
        slack_account_status: "active",
      }),
      hasAuthPlugin: true,
      tokenFeatures: { disable_password_login: true },
      routes: getRoutes,
    });

    await disconnect();
    await waitFor(() =>
      expect(router?.location.pathname).toBe("/account/profile"),
    );
    expect(await screen.findByTestId("user-locale-select")).toBeInTheDocument();

    act(() => router?.back());

    expect(router?.location.pathname).toBe("/account/profile");
    expect(screen.getByTestId("user-locale-select")).toBeInTheDocument();
  });
});

describe("collection modal routes", () => {
  it("renders the move-questions-into-dashboards modal with a single dialog", async () => {
    setupUserKeyValueEndpoints({
      namespace: "user_acknowledgement",
      key: "dashboard_question_migration_info_modal",
      value: false,
    });
    setupDashboardQuestionCandidatesEndpoint([]);

    setupAppRoutes({ initialRoute: "/collection/1/move-questions-dashboard" });

    expect(
      await screen.findByText("Move questions into their dashboards?"),
    ).toBeInTheDocument();
    expect(screen.getAllByRole("dialog")).toHaveLength(1);
  });
});

describe("dashboard entity-id deep links", () => {
  const DASHBOARD_EID = createMockEntityId("xBLdW9FsgRuB2HGhWiBa_");
  const TAB_EID = createMockEntityId("N-o1tJ9swdO4YJycqMA8P");
  const DASHCARD_EID = createMockEntityId("19JbScZRjz5mSQ7chtjuY");
  const UNKNOWN_DASHCARD_EID = "unknownDashcardEid___";
  const DASHBOARD_ID = 1;
  const FIRST_TAB_ID = 1;
  const TAB_ID = 2;
  const DASHCARD_ID = 25;
  // The tab and the dashcard that the addresses name are not the first ones.
  const DASHBOARD = createMockDashboard({
    id: DASHBOARD_ID,
    name: "E-commerce insights",
    entity_id: DASHBOARD_EID,
    tabs: [
      createMockDashboardTab({
        id: FIRST_TAB_ID,
        dashboard_id: DASHBOARD_ID,
        name: "Overview",
        entity_id: createMockEntityId("pT4vK9sWq2LmXc7RbN0yZ"),
      }),
      createMockDashboardTab({
        id: TAB_ID,
        dashboard_id: DASHBOARD_ID,
        name: "Revenue",
        entity_id: TAB_EID,
      }),
    ],
    dashcards: [
      createMockDashboardCard({
        id: 24,
        dashboard_id: DASHBOARD_ID,
        dashboard_tab_id: FIRST_TAB_ID,
        entity_id: createMockEntityId("Hg5dQ1rUe8JwSa3MnB6kC"),
      }),
      createMockDashboardCard({
        id: DASHCARD_ID,
        dashboard_id: DASHBOARD_ID,
        dashboard_tab_id: TAB_ID,
        entity_id: DASHCARD_EID,
      }),
    ],
  });
  const UNKNOWN_TAB_EID = "12".padEnd(21, "x");

  type SetupOpts = {
    initialRoute: string;
  };

  function setup({ initialRoute }: SetupOpts) {
    setupDashboardByEntityIdEndpoint(DASHBOARD);

    const { router, store } = setupAppRoutes({ initialRoute });
    return { router, store };
  }

  it("opens the dashboard by the entity_id in the path", async () => {
    const { router } = setup({
      initialRoute: `/dashboard/entity/${DASHBOARD_EID}`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe(`/dashboard/${DASHBOARD_ID}`),
    );
    expect(await screen.findByText("dashboard app")).toBeInTheDocument();
  });

  it("loads the dashboard itself and does not ask for a translation of its entity_id", async () => {
    const { router } = setup({
      initialRoute: `/dashboard/entity/${DASHBOARD_EID}?tab=${TAB_EID}#scrollTo=${DASHCARD_EID}`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe(`/dashboard/${DASHBOARD_ID}`),
    );
    expect(
      fetchMock.callHistory.calls(`path:/api/dashboard/${DASHBOARD_EID}`),
    ).toHaveLength(1);
    expect(
      fetchMock.callHistory.calls("path:/api/eid-translation/translate"),
    ).toHaveLength(0);
  });

  it("hands the loaded dashboard over to the dashboard page", async () => {
    setup({ initialRoute: `/dashboard/entity/${DASHBOARD_EID}` });

    expect(
      await screen.findByText(`handed over: ${DASHBOARD.name}`),
    ).toBeInTheDocument();
  });

  it("hands over what the server returns when the same address is opened again", async () => {
    const { router } = setup({
      initialRoute: `/dashboard/entity/${DASHBOARD_EID}`,
    });
    expect(
      await screen.findByText(`handed over: ${DASHBOARD.name}`),
    ).toBeInTheDocument();
    fetchMock.removeRoutes();
    setupDashboardByEntityIdEndpoint({
      ...DASHBOARD,
      name: "Online store insights",
    });

    act(() => {
      router?.navigate(`/dashboard/entity/${DASHBOARD_EID}`);
    });

    expect(
      await screen.findByText("handed over: Online store insights"),
    ).toBeInTheDocument();
    expect(
      fetchMock.callHistory.calls(`path:/api/dashboard/${DASHBOARD_EID}`),
    ).toHaveLength(2);
  });

  it("reports a request that fails when the same address is opened again", async () => {
    const { router, store } = setup({
      initialRoute: `/dashboard/entity/${DASHBOARD_EID}`,
    });
    expect(
      await screen.findByText(`handed over: ${DASHBOARD.name}`),
    ).toBeInTheDocument();
    fetchMock.removeRoutes();
    setupDashboardByEntityIdNotFoundEndpoint(DASHBOARD);

    act(() => {
      router?.navigate(`/dashboard/entity/${DASHBOARD_EID}`);
    });

    await waitFor(() =>
      expect(store.getState().app.errorPage).toMatchObject({ status: 404 }),
    );
    expect(router?.location.pathname).toBe(
      `/dashboard/entity/${DASHBOARD_EID}`,
    );
    expect(screen.queryByText("dashboard app")).not.toBeInTheDocument();
    expect(
      fetchMock.callHistory.calls(`path:/api/dashboard/${DASHBOARD_EID}`),
    ).toHaveLength(2);
  });

  it("does not hand the dashboard over from an address that stays on the not found page", async () => {
    const { router } = setup({
      initialRoute: `/dashboard/entity/${DASHBOARD_EID}?tab=${UNKNOWN_TAB_EID}`,
    });
    expect(
      await screen.findByText("We're a little lost..."),
    ).toBeInTheDocument();

    act(() => {
      router?.navigate(`/dashboard/${DASHBOARD_ID}`);
    });

    expect(await screen.findByText("dashboard app")).toBeInTheDocument();
    expect(
      screen.queryByText(`handed over: ${DASHBOARD.name}`),
    ).not.toBeInTheDocument();
  });

  it("requests the dashboard again for another address of the same dashboard", async () => {
    const { router } = setup({
      initialRoute: `/dashboard/entity/${DASHBOARD_EID}?tab=${UNKNOWN_TAB_EID}`,
    });
    expect(
      await screen.findByText("We're a little lost..."),
    ).toBeInTheDocument();
    fetchMock.removeRoutes();
    setupDashboardByEntityIdEndpoint({
      ...DASHBOARD,
      name: "Online store insights",
    });

    act(() => {
      router?.navigate(`/dashboard/entity/${DASHBOARD_EID}?tab=${TAB_EID}`);
    });

    expect(
      await screen.findByText("handed over: Online store insights"),
    ).toBeInTheDocument();
  });

  it("forgets the loaded dashboard when the address it redirects to has no dashboard page", async () => {
    const { router, store } = setup({
      initialRoute: `/dashboard/entity/${DASHBOARD_EID}/no-such-page`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe(
        `/dashboard/${DASHBOARD_ID}/no-such-page`,
      ),
    );
    await waitFor(() =>
      expect(store.getState().dashboard.prefetchedDashboard).toBeNull(),
    );
  });

  it("caches the dashboard under its numeric ID", async () => {
    const { router, store } = setup({
      initialRoute: `/dashboard/entity/${DASHBOARD_EID}`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe(`/dashboard/${DASHBOARD_ID}`),
    );
    const cached = dashboardApi.endpoints.getDashboard.select({
      id: DASHBOARD_ID,
    })(store.getState());
    expect(cached.data).toEqual(DASHBOARD);
  });

  it("keeps the sub-path and the other query parameters", async () => {
    const { router } = setup({
      initialRoute: `/dashboard/entity/${DASHBOARD_EID}/move?category=Gizmo&tab=${TAB_EID}`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe(`/dashboard/${DASHBOARD_ID}/move`),
    );
    expect(router?.location.search).toBe(`?category=Gizmo&tab=${TAB_ID}`);
  });

  it("swaps the tab and the scrollTo dashcard entity_ids for their numeric ids", async () => {
    const { router } = setup({
      initialRoute: `/dashboard/entity/${DASHBOARD_EID}?tab=${TAB_EID}#scrollTo=${DASHCARD_EID}`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe(`/dashboard/${DASHBOARD_ID}`),
    );
    expect(router?.location.search).toBe(`?tab=${TAB_ID}`);
    expect(router?.location.hash).toBe(`#scrollTo=${DASHCARD_ID}`);
  });

  it("keeps a numeric tab id as it is", async () => {
    const { router } = setup({
      initialRoute: `/dashboard/entity/${DASHBOARD_EID}?tab=${TAB_ID}`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe(`/dashboard/${DASHBOARD_ID}`),
    );
    expect(router?.location.search).toBe(`?tab=${TAB_ID}`);
  });

  it("swaps only the tab parameter when another parameter holds the same entity_id", async () => {
    const { router } = setup({
      initialRoute: `/dashboard/entity/${DASHBOARD_EID}?note=${TAB_EID}&tab=${TAB_EID}`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe(`/dashboard/${DASHBOARD_ID}`),
    );
    expect(router?.location.search).toBe(`?note=${TAB_EID}&tab=${TAB_ID}`);
  });

  it("swaps a tab entity_id that is percent-encoded in the address", async () => {
    const encodedTabEid = TAB_EID.replace("-", "%2D");
    const { router } = setup({
      initialRoute: `/dashboard/entity/${DASHBOARD_EID}?tab=${encodedTabEid}`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe(`/dashboard/${DASHBOARD_ID}`),
    );
    expect(router?.location.search).toBe(`?tab=${TAB_ID}`);
  });

  it("drops a scrollTo entity_id that doesn't exist and keeps the rest of the hash", async () => {
    const { router } = setup({
      initialRoute: `/dashboard/entity/${DASHBOARD_EID}#scrollTo=${UNKNOWN_DASHCARD_EID}&fullscreen`,
    });

    expect(await screen.findByText("dashboard app")).toBeInTheDocument();
    expect(router?.location.pathname).toBe(`/dashboard/${DASHBOARD_ID}`);
    expect(router?.location.hash).toBe("#fullscreen");
  });

  it("keeps a hash without entity_ids as it is", async () => {
    const { router } = setup({
      initialRoute: `/dashboard/entity/${DASHBOARD_EID}#scrollTo=${DASHCARD_ID}&refresh=60`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe(`/dashboard/${DASHBOARD_ID}`),
    );
    expect(router?.location.hash).toBe(`#scrollTo=${DASHCARD_ID}&refresh=60`);
  });

  it("shows a 404 for a tab entity_id that doesn't exist, even when it starts with a number", async () => {
    setup({
      initialRoute: `/dashboard/entity/${DASHBOARD_EID}?tab=${UNKNOWN_TAB_EID}`,
    });

    expect(
      await screen.findByText("We're a little lost..."),
    ).toBeInTheDocument();
  });
});

const DOCUMENT_ENTITY_ID = createMockEntityId("Q33LGfG6-NfCnhhzXXbeW");
const DOCUMENT = createMockDocument({
  id: 7,
  name: "Quarterly planning notes",
});
const DOCUMENT_ENTITY_ID_ROUTE = `/document/entity/${DOCUMENT_ENTITY_ID}`;

describe("entity ID routes", () => {
  afterEach(reinitialize);

  const SNIPPET = createMockNativeQuerySnippet({
    id: 7,
    name: "Active customers filter",
    entity_id: createMockEntityId("SxK3Lg37DTANoAntMdKwi"),
  });

  type SetupOpts = {
    initialRoute: string;
  };

  /** Loads the document by the numeric ID in the URL, as the document page does. */
  function DocumentTitle() {
    const { id } = useParams();
    const { data: document } = useGetDocumentQuery({ id: Number(id) });

    return <div>{document?.name}</div>;
  }

  /** Renders only the app's entity ID routes, with stand-ins for the pages they redirect to. */
  function setup({ initialRoute }: SetupOpts) {
    const { router, store } = renderRoutes(
      () => [
        ...getEntityIdRoutes(),
        { path: "start", element: <div>start page</div> },
        { path: "document/:id/*", element: <DocumentTitle /> },
        { path: "*", element: <div>destination</div> },
      ],
      { initialRoute },
    );

    return { router, store };
  }

  describe("the redirect, seen on the document route", () => {
    beforeEach(() => {
      setupDocumentEndpoints(DOCUMENT);
    });

    it("loads the entity by its entity ID and redirects to its URL", async () => {
      setupDocumentByEntityIdEndpoint(DOCUMENT_ENTITY_ID, DOCUMENT);
      const { router } = setup({ initialRoute: DOCUMENT_ENTITY_ID_ROUTE });

      await waitFor(() =>
        expect(router?.location.pathname).toBe(`/document/${DOCUMENT.id}`),
      );
      expect(await screen.findByText(DOCUMENT.name)).toBeInTheDocument();
    });

    it("keeps the sub-path, the query string and the hash", async () => {
      setupDocumentByEntityIdEndpoint(DOCUMENT_ENTITY_ID, DOCUMENT);
      const { router } = setup({
        initialRoute: `${DOCUMENT_ENTITY_ID_ROUTE}/comments/all?logo=false#section-2`,
      });

      await waitFor(() =>
        expect(router?.location.pathname).toBe(
          `/document/${DOCUMENT.id}/comments/all`,
        ),
      );
      expect(router?.location.search).toBe("?logo=false");
      expect(router?.location.hash).toBe("#section-2");
    });

    it.each(["what%3F", "a%2Fb", "..%2F..%2Fauth%2Flogout"])(
      "keeps the encoded sub-path %s as it is",
      async (subPath) => {
        setupDocumentByEntityIdEndpoint(DOCUMENT_ENTITY_ID, DOCUMENT);
        const { router } = setup({
          initialRoute: `${DOCUMENT_ENTITY_ID_ROUTE}/${subPath}`,
        });

        await waitFor(() =>
          expect(router?.location.pathname).toBe(
            `/document/${DOCUMENT.id}/${subPath}`,
          ),
        );
      },
    );

    it("does not request the entity again from the page it redirects to", async () => {
      setupDocumentByEntityIdEndpoint(DOCUMENT_ENTITY_ID, DOCUMENT);
      setup({ initialRoute: DOCUMENT_ENTITY_ID_ROUTE });

      expect(await screen.findByText(DOCUMENT.name)).toBeInTheDocument();
      expect(
        fetchMock.callHistory.calls(`path:/api/document/${DOCUMENT_ENTITY_ID}`),
      ).toHaveLength(1);
      expect(
        fetchMock.callHistory.calls(`path:/api/document/${DOCUMENT.id}`),
      ).toHaveLength(0);
    });

    it("replaces the entity ID address in the browser history", async () => {
      setupDocumentByEntityIdEndpoint(DOCUMENT_ENTITY_ID, DOCUMENT);
      const { router } = setup({ initialRoute: "/start" });

      act(() => router?.navigate(DOCUMENT_ENTITY_ID_ROUTE));
      await waitFor(() =>
        expect(router?.location.pathname).toBe(`/document/${DOCUMENT.id}`),
      );
      act(() => router?.back());

      expect(router?.location.pathname).toBe("/start");
      expect(screen.getByText("start page")).toBeInTheDocument();
    });

    it("shows the not found page when the value is not an entity ID", async () => {
      setup({ initialRoute: `/document/entity/${DOCUMENT.id}` });

      expect(
        await screen.findByText("We're a little lost..."),
      ).toBeInTheDocument();
      expect(fetchMock.callHistory.calls()).toHaveLength(0);
    });

    it("reports a failed load to the app's error page", async () => {
      setupDocumentErrorEndpoint(DOCUMENT_ENTITY_ID, { status: 404 });
      const { router, store } = setup({
        initialRoute: DOCUMENT_ENTITY_ID_ROUTE,
      });

      await waitFor(() =>
        expect(store.getState().app.errorPage).toMatchObject({ status: 404 }),
      );
      expect(router?.location.pathname).toBe(DOCUMENT_ENTITY_ID_ROUTE);
    });

    it("does not report an earlier failure again while the same address loads anew", async () => {
      setupDocumentErrorEndpoint(DOCUMENT_ENTITY_ID, { status: 403 });
      const { router, store } = setup({
        initialRoute: DOCUMENT_ENTITY_ID_ROUTE,
      });
      await waitFor(() =>
        expect(store.getState().app.errorPage).toMatchObject({ status: 403 }),
      );
      const retry = defer<Document>();
      fetchMock.removeRoutes();
      setupDocumentByEntityIdEndpoint(DOCUMENT_ENTITY_ID, retry.promise);

      act(() => {
        router?.navigate("/start");
      });
      act(() => {
        router?.navigate(DOCUMENT_ENTITY_ID_ROUTE);
      });
      await waitFor(() =>
        expect(
          fetchMock.callHistory.calls(
            `path:/api/document/${DOCUMENT_ENTITY_ID}`,
          ),
        ).toHaveLength(2),
      );

      expect(store.getState().app.errorPage).toBeNull();
      retry.resolve(DOCUMENT);
      await waitFor(() =>
        expect(router?.location.pathname).toBe(`/document/${DOCUMENT.id}`),
      );
    });
  });

  it("opens a snippet by its entity ID and caches it under its numeric ID", async () => {
    setupNativeQuerySnippetByEntityIdEndpoint(SNIPPET);
    const { router, store } = setup({
      initialRoute: `/snippet/entity/${SNIPPET.entity_id}`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe(
        `/data-studio/snippets/${SNIPPET.id}`,
      ),
    );
    const cached = snippetApi.endpoints.getSnippet.select(SNIPPET.id)(
      store.getState(),
    );
    expect(cached.data).toEqual(SNIPPET);
  });

  it("opens a transform by its entity ID and caches it under its numeric ID", async () => {
    const entityId = createMockEntityId("gNAIM3vXZLQrgoTtn8Ck4");
    const transform = createMockTransform({
      id: 7,
      name: "Revenue by category",
    });
    setupGetTransformByEntityIdEndpoint(entityId, transform);
    const { router, store } = setup({
      initialRoute: `/transform/entity/${entityId}`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe(
        `/data-studio/transforms/${transform.id}`,
      ),
    );
    const cached = transformApi.endpoints.getTransform.select(transform.id)(
      store.getState(),
    );
    expect(cached.data).toEqual(transform);
  });

  it("opens a transform test by its entity ID when transform testing is available", async () => {
    const test = createMockTransformTest({
      id: 7,
      transform_id: 3,
      name: "Refunded orders are excluded",
      entity_id: "QGD3Qgbdvx6d3ES4aqVRV",
    });
    setupGetTransformTestByEntityIdEndpoint(test);
    mockSettings({
      "token-features": createMockTokenFeatures({ "transforms-testing": true }),
    });
    setupEnterpriseOnlyPlugin("data-testing");
    const { router } = setup({
      initialRoute: `/transform-test/entity/${test.entity_id}`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe(
        "/data-studio/transforms/3/tests/7",
      ),
    );
  });

  it("has no transform test route when transform testing is not available", async () => {
    const initialRoute = "/transform-test/entity/QGD3Qgbdvx6d3ES4aqVRV";
    const { router } = setup({ initialRoute });

    expect(await screen.findByText("destination")).toBeInTheDocument();
    expect(router?.location.pathname).toBe(initialRoute);
  });

  it("opens a timeline by its entity ID and caches it under its numeric ID", async () => {
    const entityId = createMockEntityId("qMW2CX_Ogce_OizqQjyYa");
    const timeline = createMockTimeline({
      id: 7,
      name: "Marketing campaigns",
      collection_id: 5,
      collection: createMockCollection({ id: 5, name: "Marketing" }),
    });
    setupTimelineByEntityIdEndpoint(entityId, timeline);
    const { router, store } = setup({
      initialRoute: `/timeline/entity/${entityId}`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe(
        "/collection/5-marketing/timelines/7",
      ),
    );
    const cached = timelineApi.endpoints.getTimeline.select({
      id: timeline.id,
      include: "events",
    })(store.getState());
    expect(cached.data).toEqual(timeline);
  });

  it("opens a timeline of the root collection by its entity ID", async () => {
    const entityId = createMockEntityId("L8mVGHQFudEKh0iVdnW42");
    const timeline = createMockTimeline({
      id: 7,
      name: "Product launches",
      collection_id: null,
      collection: createMockCollection({ id: "root", name: "Our analytics" }),
    });
    setupTimelineByEntityIdEndpoint(entityId, timeline);
    const { router } = setup({
      initialRoute: `/timeline/entity/${entityId}`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe("/collection/root/timelines/7"),
    );
  });

  it("opens a timeline event by its entity ID and caches it under its numeric ID", async () => {
    const entityId = createMockEntityId("iqD6mVK_mGnL8t2b-Jgd_");
    const event = createMockTimelineEvent({
      id: 9,
      timeline_id: 7,
      name: "Black Friday sale",
    });
    const timeline = createMockTimeline({
      id: 7,
      name: "Marketing campaigns",
      collection_id: 5,
      collection: createMockCollection({ id: 5, name: "Marketing" }),
      events: [event],
    });
    setupTimelineEventByEntityIdEndpoint(entityId, event);
    setupTimelineEndpoint(timeline);
    const { router, store } = setup({
      initialRoute: `/timeline-event/entity/${entityId}`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe(
        "/collection/5-marketing/timelines/7/events/9/edit",
      ),
    );
    const cachedEvent = timelineEventApi.endpoints.getTimelineEvent.select(
      event.id,
    )(store.getState());
    expect(cachedEvent.data).toEqual(event);
    const cachedTimeline = timelineApi.endpoints.getTimeline.select({
      id: timeline.id,
      include: "events",
    })(store.getState());
    expect(cachedTimeline.data).toEqual(timeline);
  });

  it.each([
    {
      name: "a user who cannot change the timeline",
      canWrite: false,
      isArchived: false,
    },
    { name: "an archived event", canWrite: true, isArchived: true },
  ])(
    "opens the timeline instead of the edit form for $name",
    async ({ canWrite, isArchived }) => {
      const entityId = createMockEntityId("iqD6mVK_mGnL8t2b-Jgd_");
      const event = createMockTimelineEvent({
        id: 9,
        timeline_id: 7,
        name: "Black Friday sale",
        archived: isArchived,
      });
      const timeline = createMockTimeline({
        id: 7,
        name: "Marketing campaigns",
        collection_id: 5,
        collection: createMockCollection({
          id: 5,
          name: "Marketing",
          can_write: canWrite,
        }),
      });
      setupTimelineEventByEntityIdEndpoint(entityId, event);
      setupTimelineEndpoint(timeline);
      const { router } = setup({
        initialRoute: `/timeline-event/entity/${entityId}`,
      });

      await waitFor(() =>
        expect(router?.location.pathname).toBe(
          "/collection/5-marketing/timelines/7",
        ),
      );
    },
  );

  it.each([
    {
      name: "an event that opens in its edit form",
      isArchived: false,
      expectedPathname: "/collection/5-marketing/timelines/7/events/9/edit",
    },
    {
      name: "an event that opens in its timeline",
      isArchived: true,
      expectedPathname: "/collection/5-marketing/timelines/7",
    },
  ])(
    "leaves out the sub-path of $name",
    async ({ isArchived, expectedPathname }) => {
      const entityId = createMockEntityId("iqD6mVK_mGnL8t2b-Jgd_");
      const event = createMockTimelineEvent({
        id: 9,
        timeline_id: 7,
        name: "Black Friday sale",
        archived: isArchived,
      });
      const timeline = createMockTimeline({
        id: 7,
        name: "Marketing campaigns",
        collection_id: 5,
        collection: createMockCollection({ id: 5, name: "Marketing" }),
      });
      setupTimelineEventByEntityIdEndpoint(entityId, event);
      setupTimelineEndpoint(timeline);
      const { router } = setup({
        initialRoute: `/timeline-event/entity/${entityId}/move?source=email`,
      });

      await waitFor(() =>
        expect(router?.location.pathname).toBe(expectedPathname),
      );
      expect(router?.location.search).toBe("?source=email");
    },
  );

  it("does not report an earlier failure of a timeline while it loads again for another event", async () => {
    const saleEntityId = createMockEntityId("iqD6mVK_mGnL8t2b-Jgd_");
    const launchEntityId = createMockEntityId("Zr1cXo8nPq5-TfU3wVbKe");
    const sale = createMockTimelineEvent({
      id: 9,
      timeline_id: 7,
      name: "Black Friday sale",
    });
    const launch = createMockTimelineEvent({
      id: 10,
      timeline_id: 7,
      name: "Spring collection launch",
    });
    const timeline = createMockTimeline({
      id: 7,
      name: "Marketing campaigns",
      collection_id: 5,
      collection: createMockCollection({ id: 5, name: "Marketing" }),
      events: [sale, launch],
    });
    setupTimelineEventByEntityIdEndpoint(saleEntityId, sale);
    setupTimelineEndpointError(timeline.id);
    const { router, store } = setup({
      initialRoute: `/timeline-event/entity/${saleEntityId}`,
    });
    await waitFor(() =>
      expect(store.getState().app.errorPage).toMatchObject({ status: 500 }),
    );
    const retry = defer<Timeline>();
    fetchMock.removeRoutes();
    setupTimelineEventByEntityIdEndpoint(launchEntityId, launch);
    setupTimelineEndpoint(timeline, retry.promise);

    act(() => {
      router?.navigate(`/timeline-event/entity/${launchEntityId}`);
    });
    await waitFor(() =>
      expect(
        fetchMock.callHistory.calls(`path:/api/timeline/${timeline.id}`),
      ).toHaveLength(2),
    );

    expect(store.getState().app.errorPage).toBeNull();
    retry.resolve(timeline);
    await waitFor(() =>
      expect(router?.location.pathname).toBe(
        "/collection/5-marketing/timelines/7/events/10/edit",
      ),
    );
  });

  it("opens an action by its entity ID and caches it under its numeric ID", async () => {
    const action = createMockQueryAction({
      id: 7,
      name: "Reset order total",
      entity_id: createMockEntityId("DCHUxhG7_ZGpJFEnOSIQP"),
    });
    setupActionByEntityIdEndpoint(action);
    const { router, store } = setup({
      initialRoute: `/action/entity/${action.entity_id}`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe("/data-studio/actions/7"),
    );
    const cached = actionApi.endpoints.getAction.select({ id: action.id })(
      store.getState(),
    );
    expect(cached.data).toEqual(action);
  });

  it("opens a segment by its entity ID and caches it under its numeric ID", async () => {
    const entityId = createMockEntityId("0FOcxxBpOwgzlF7888IJn");
    const table = createMockTable({ id: 9, db_id: 3, schema: "public" });
    const segment = createMockSegment({
      id: 7,
      name: "Large orders",
      table_id: table.id,
    });
    setupSegmentByEntityIdEndpoint(entityId, segment);
    setupTableQueryMetadataEndpoint(table);
    const { router, store } = setup({
      initialRoute: `/segment/entity/${entityId}`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe(
        "/data-studio/data/database/3/schema/3:public/table/9/segments/7",
      ),
    );
    const cached = segmentApi.endpoints.getSegment.select(segment.id)(
      store.getState(),
    );
    expect(cached.data).toEqual(segment);
  });

  it("reports a failed request for the table of a segment", async () => {
    const entityId = createMockEntityId("0FOcxxBpOwgzlF7888IJn");
    const segment = createMockSegment({
      id: 7,
      name: "Large orders",
      table_id: 9,
    });
    setupSegmentByEntityIdEndpoint(entityId, segment);
    setupTableQueryMetadataEndpointError(segment.table_id);
    const initialRoute = `/segment/entity/${entityId}`;
    const { router, store } = setup({ initialRoute });

    await waitFor(() =>
      expect(store.getState().app.errorPage).toMatchObject({ status: 500 }),
    );
    expect(router?.location.pathname).toBe(initialRoute);
  });

  it("reports a failed request for the table again when the address is opened a second time", async () => {
    const entityId = createMockEntityId("0FOcxxBpOwgzlF7888IJn");
    const segment = createMockSegment({
      id: 7,
      name: "Large orders",
      table_id: 9,
    });
    setupSegmentByEntityIdEndpoint(entityId, segment);
    setupTableQueryMetadataEndpointError(segment.table_id);
    const initialRoute = `/segment/entity/${entityId}`;
    const { router, store } = setup({ initialRoute });
    await waitFor(() =>
      expect(store.getState().app.errorPage).toMatchObject({ status: 500 }),
    );

    act(() => {
      router?.navigate("/start");
    });
    expect(store.getState().app.errorPage).toBeNull();
    act(() => {
      router?.navigate(initialRoute);
    });

    await waitFor(() =>
      expect(store.getState().app.errorPage).toMatchObject({ status: 500 }),
    );
    expect(
      fetchMock.callHistory.calls(
        `path:/api/table/${segment.table_id}/query_metadata`,
      ),
    ).toHaveLength(2);
  });

  it("does not report an earlier failure of a table while it loads again for another segment", async () => {
    const largeOrdersEntityId = createMockEntityId("0FOcxxBpOwgzlF7888IJn");
    const recentOrdersEntityId = createMockEntityId("Wm4sYh2QdE9-LkJ6vNx0R");
    const table = createMockTable({ id: 9, db_id: 3, schema: "public" });
    const largeOrders = createMockSegment({
      id: 7,
      name: "Large orders",
      table_id: table.id,
    });
    const recentOrders = createMockSegment({
      id: 8,
      name: "Recent orders",
      table_id: table.id,
    });
    setupSegmentByEntityIdEndpoint(largeOrdersEntityId, largeOrders);
    setupTableQueryMetadataEndpointError(table.id);
    const { router, store } = setup({
      initialRoute: `/segment/entity/${largeOrdersEntityId}`,
    });
    await waitFor(() =>
      expect(store.getState().app.errorPage).toMatchObject({ status: 500 }),
    );
    const retry = defer<Table>();
    fetchMock.removeRoutes();
    setupSegmentByEntityIdEndpoint(recentOrdersEntityId, recentOrders);
    setupTableQueryMetadataEndpoint(table, retry.promise);

    act(() => {
      router?.navigate(`/segment/entity/${recentOrdersEntityId}`);
    });
    await waitFor(() =>
      expect(
        fetchMock.callHistory.calls(
          `path:/api/table/${table.id}/query_metadata`,
        ),
      ).toHaveLength(2),
    );

    expect(store.getState().app.errorPage).toBeNull();
    retry.resolve(table);
    await waitFor(() =>
      expect(router?.location.pathname).toBe(
        "/data-studio/data/database/3/schema/3:public/table/9/segments/8",
      ),
    );
  });

  describe("moving from one entity address to another", () => {
    const DASHBOARD = createMockDashboard({
      id: 1,
      name: "E-commerce insights",
      entity_id: createMockEntityId("xBLdW9FsgRuB2HGhWiBa_"),
    });
    const UNKNOWN_TAB_ENTITY_ID = "12".padEnd(21, "x");

    /** Opens a dashboard address that stays on the not found page, with its dashboard loaded. */
    async function setupOnNotFound() {
      setupDashboardByEntityIdEndpoint(DASHBOARD);
      const { router } = setup({
        initialRoute: `/dashboard/entity/${DASHBOARD.entity_id}?tab=${UNKNOWN_TAB_ENTITY_ID}`,
      });
      expect(
        await screen.findByText("We're a little lost..."),
      ).toBeInTheDocument();

      return { router };
    }

    it("redirects to the entity of the new address, not the one loaded before", async () => {
      const entityId = createMockEntityId("HyB3nRtqb7pBPhFG26evI");
      const collection = createMockCollection({ id: 5, name: "Marketing" });
      setupCollectionByEntityIdEndpoint(entityId, collection);
      const { router } = await setupOnNotFound();

      act(() => {
        router?.navigate(`/collection/entity/${entityId}`);
      });

      await waitFor(() =>
        expect(router?.location.pathname).toBe("/collection/5"),
      );
    });

    it("opens a route that needs a second request", async () => {
      const entityId = createMockEntityId("0FOcxxBpOwgzlF7888IJn");
      const table = createMockTable({ id: 9, db_id: 3, schema: "public" });
      const segment = createMockSegment({
        id: 7,
        name: "Large orders",
        table_id: table.id,
      });
      setupSegmentByEntityIdEndpoint(entityId, segment);
      setupTableQueryMetadataEndpoint(table);
      const { router } = await setupOnNotFound();

      act(() => {
        router?.navigate(`/segment/entity/${entityId}`);
      });

      await waitFor(() =>
        expect(router?.location.pathname).toBe(
          "/data-studio/data/database/3/schema/3:public/table/9/segments/7",
        ),
      );
    });
  });

  it("opens a measure by its entity ID and caches it under its numeric ID", async () => {
    const entityId = createMockEntityId("Tbhlw5PiFlq74KKxlpw5o");
    const table = createMockTable({ id: 9, db_id: 3, schema: "public" });
    const measure = createMockMeasure({
      id: 7,
      name: "Total revenue",
      table_id: table.id,
    });
    setupMeasureByEntityIdEndpoint(entityId, measure);
    setupTableQueryMetadataEndpoint(table);
    const { router, store } = setup({
      initialRoute: `/measure/entity/${entityId}`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe(
        "/data-studio/data/database/3/schema/3:public/table/9/measures/7",
      ),
    );
    const cached = measureApi.endpoints.getMeasure.select(measure.id)(
      store.getState(),
    );
    expect(cached.data).toEqual(measure);
  });

  it("opens a question by its entity ID and caches it under its numeric ID", async () => {
    const question = createMockCard({
      id: 7,
      name: "Aerodynamic Copper Knife trend",
      type: "question",
      entity_id: createMockEntityId("BQAQ6YNiUIMfmAPLpSKQW"),
    });
    setupCardByEntityIdEndpoints(question);
    const { router, store } = setup({
      initialRoute: `/question/entity/${question.entity_id}/notebook`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe("/question/7/notebook"),
    );
    const cached = cardApi.endpoints.getCard.select({ id: question.id })(
      store.getState(),
    );
    expect(cached.data).toEqual(question);
    expect(
      fetchMock.callHistory.calls("path:/api/eid-translation/translate"),
    ).toHaveLength(0);
  });

  it.each([
    "/question/ENTITY/BQAQ6YNiUIMfmAPLpSKQW/notebook",
    "/question/entity/%42QAQ6YNiUIMfmAPLpSKQW/notebook",
  ])(
    "opens the question and keeps the sub-path for %s",
    async (initialRoute) => {
      const question = createMockCard({
        id: 7,
        name: "Aerodynamic Copper Knife trend",
        type: "question",
        entity_id: createMockEntityId("BQAQ6YNiUIMfmAPLpSKQW"),
      });
      setupCardByEntityIdEndpoints(question);
      const { router } = setup({ initialRoute });

      await waitFor(() =>
        expect(router?.location.pathname).toBe("/question/7/notebook"),
      );
    },
  );

  it("opens a collection by its entity ID and caches it under its numeric ID", async () => {
    const entityId = createMockEntityId("HyB3nRtqb7pBPhFG26evI");
    const collection = createMockCollection({
      id: 5,
      name: "Marketing",
      entity_id: entityId,
    });
    setupCollectionByEntityIdEndpoint(entityId, collection);
    const { router, store } = setup({
      initialRoute: `/collection/entity/${entityId}/timelines`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe("/collection/5/timelines"),
    );
    const cached = collectionApi.endpoints.getCollection.select({
      id: collection.id,
    })(store.getState());
    expect(cached.data).toEqual(collection);
    expect(
      fetchMock.callHistory.calls("path:/api/eid-translation/translate"),
    ).toHaveLength(0);
  });

  it("opens a model by its entity ID and caches it under its numeric ID", async () => {
    const model = createMockCard({
      id: 7,
      name: "Orders + People",
      type: "model",
      entity_id: createMockEntityId("_GiVL6zYmsnBb1oqLCp4u"),
    });
    setupCardByEntityIdEndpoints(model);
    const { router, store } = setup({
      initialRoute: `/model/entity/${model.entity_id}`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe("/model/7-orders-people"),
    );
    const cached = cardApi.endpoints.getCard.select({ id: model.id })(
      store.getState(),
    );
    expect(cached.data).toEqual(model);
  });

  it("opens a metric by its entity ID and caches it under its numeric ID", async () => {
    const metric = createMockCard({
      id: 7,
      name: "Number of Orders",
      type: "metric",
      entity_id: createMockEntityId("8EdazRgPwfxdiltp7NCjS"),
    });
    setupCardByEntityIdEndpoints(metric);
    const { router, store } = setup({
      initialRoute: `/metric/entity/${metric.entity_id}`,
    });

    await waitFor(() => expect(router?.location.pathname).toBe("/metric/7"));
    const cached = cardApi.endpoints.getCard.select({ id: metric.id })(
      store.getState(),
    );
    expect(cached.data).toEqual(metric);
  });

  it("opens a card on the page for its own type, whichever card route was used", async () => {
    const question = createMockCard({
      id: 7,
      name: "Aerodynamic Copper Knife trend",
      type: "question",
      entity_id: createMockEntityId("BQAQ6YNiUIMfmAPLpSKQW"),
    });
    setupCardByEntityIdEndpoints(question);
    const { router } = setup({
      initialRoute: `/model/entity/${question.entity_id}`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe(
        "/question/7-aerodynamic-copper-knife-trend",
      ),
    );
  });

  it("keeps the sub-path of a card that opens on the page for the type of the route", async () => {
    const model = createMockCard({
      id: 7,
      name: "Orders + People",
      type: "model",
      entity_id: createMockEntityId("_GiVL6zYmsnBb1oqLCp4u"),
    });
    setupCardByEntityIdEndpoints(model);
    const { router } = setup({
      initialRoute: `/model/entity/${model.entity_id}/columns`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe("/model/7-orders-people/columns"),
    );
  });

  it.each<{
    name: string;
    cardType: CardType;
    route: string;
    expectedPathname: string;
  }>([
    {
      name: "a question opened through the model route",
      cardType: "question",
      route: "model",
      expectedPathname: "/question/7-orders-people",
    },
    {
      name: "a model opened through the metric route",
      cardType: "model",
      route: "metric",
      expectedPathname: "/model/7-orders-people",
    },
  ])(
    "leaves out the sub-path of $name",
    async ({ cardType, route, expectedPathname }) => {
      const card = createMockCard({
        id: 7,
        name: "Orders + People",
        type: cardType,
        entity_id: createMockEntityId("_GiVL6zYmsnBb1oqLCp4u"),
      });
      setupCardByEntityIdEndpoints(card);
      const { router } = setup({
        initialRoute: `/${route}/entity/${card.entity_id}/columns`,
      });

      await waitFor(() =>
        expect(router?.location.pathname).toBe(expectedPathname),
      );
    },
  );

  describe("question entity-id deep links", () => {
    const CARD = createMockCard({
      id: 12,
      entity_id: createMockEntityId("wvy0RDfFnzqhjvS6lUsVU"),
    });
    const OTHER_CARD = createMockCard({
      id: 7,
      entity_id: createMockEntityId("C2xb1oSn8NYuYaMbTZJJx"),
    });
    const WRONG_CARD_URL = "path:/api/card/12";

    afterEach(() => {
      mockRenderRealQueryBuilder = false;
    });

    function setup({ initialRoute }: { initialRoute: string }) {
      setupCardByEntityIdEndpoints(CARD);
      setupCardByEntityIdEndpoints(OTHER_CARD);
      fetchMock.get(WRONG_CARD_URL, 404);
      return setupAppRoutes({ initialRoute });
    }

    it.each([
      { suffix: "", card: OTHER_CARD },
      { suffix: "/notebook", card: OTHER_CARD },
      { suffix: "/notebook", card: CARD },
    ])(
      "redirects /question/entity/<entity id>$suffix to /question/<id>$suffix",
      async ({ suffix, card }) => {
        const { router } = setup({
          initialRoute: `/question/entity/${card.entity_id}${suffix}`,
        });

        await waitFor(() =>
          expect(router?.location.pathname).toBe(
            `/question/${card.id}${suffix}`,
          ),
        );
        expect(await screen.findByText("query builder")).toBeInTheDocument();
        expect(
          fetchMock.callHistory.calls(`path:/api/card/${card.entity_id}`),
        ).toHaveLength(1);
      },
    );

    it("reports a 404 without requesting /api/card/12 when the entity id starts with 12", async () => {
      // the real query builder would request the card if the route took the
      // entity id for a question slug
      mockRenderRealQueryBuilder = true;
      const entityId = "12".padEnd(21, "x");
      fetchMock.get(`path:/api/card/${entityId}`, 404);
      const { router, store } = setup({
        initialRoute: `/question/entity/${entityId}`,
      });

      await waitFor(() =>
        expect(store.getState().app.errorPage).toMatchObject({ status: 404 }),
      );
      expect(router?.location.pathname).toBe(`/question/entity/${entityId}`);
      expect(fetchMock.callHistory.calls(WRONG_CARD_URL)).toHaveLength(0);
    });
  });
});
