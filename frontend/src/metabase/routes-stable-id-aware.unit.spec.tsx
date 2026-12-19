import { act, waitFor } from "@testing-library/react";
import fetchMock from "fetch-mock";
import { useEffect, useState } from "react";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupActionByEntityIdEndpoint,
  setupActionsEndpoints,
  setupBookmarksEndpoints,
  setupCardByEntityIdEndpoints,
  setupCardsEndpoints,
  setupCollectionByEntityIdEndpoint,
  setupCollectionItemsEndpoint,
  setupCollectionsEndpoints,
  setupDashboardByEntityIdEndpoint,
  setupDashboardByEntityIdNotFoundEndpoint,
  setupDashboardEndpoints,
  setupDashboardQueryMetadataEndpoint,
  setupDatabasesEndpoints,
  setupDocumentByEntityIdEndpoint,
  setupDocumentEndpoints,
  setupDocumentErrorEndpoint,
  setupGetTransformByEntityIdEndpoint,
  setupGetTransformTestByEntityIdEndpoint,
  setupMeasureByEntityIdEndpoint,
  setupNativeQuerySnippetByEntityIdEndpoint,
  setupSearchEndpoints,
  setupSegmentByEntityIdEndpoint,
  setupTableEndpoints,
  setupTimelineByEntityIdEndpoint,
  setupTimelineEventByEntityIdEndpoint,
} from "__support__/server-mocks";
import { setupNotificationChannelsEndpoints } from "__support__/server-mocks/pulse";
import { mockSettings } from "__support__/settings";
import { createMockEntitiesState } from "__support__/store";
import { renderRoutes, screen, waitForDashboardToLoad } from "__support__/ui";
import {
  actionApi,
  cardApi,
  collectionApi,
  dashboardApi,
  documentApi,
  measureApi,
  segmentApi,
  skipToken,
  snippetApi,
  timelineApi,
  timelineEventApi,
  transformApi,
  useGetDocumentQuery,
} from "metabase/api";
import { DashboardApp } from "metabase/dashboard/containers/DashboardApp/DashboardApp";
import { getPrefetchedDashboard } from "metabase/dashboard/selectors";
import { reinitialize } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { useParams } from "metabase/router";
import { extractEntityId } from "metabase/urls";
import { defer } from "metabase/utils/promise";
import { registerVisualizations } from "metabase/visualizations/register";
import type { CardType, Document } from "metabase-types/api";
import {
  createMockCard,
  createMockCollection,
  createMockDashboard,
  createMockDashboardCard,
  createMockDashboardQueryMetadata,
  createMockDashboardTab,
  createMockDatabase,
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

import { getEntityIdRoutes } from "./routes-stable-id-aware";

registerVisualizations();

describe("dashboard entity-id deep links", () => {
  const DASHBOARD_EID = createMockEntityId("xBLdW9FsgRuB2HGhWiBa_");
  const TAB_EID = createMockEntityId("N-o1tJ9swdO4YJycqMA8P");
  const DASHCARD_EID = createMockEntityId("19JbScZRjz5mSQ7chtjuY");
  const UNKNOWN_DASHCARD_EID = "unknownDashcardEid___";
  const DASHBOARD_ID = 1;
  const DASHBOARD_PATH = "/dashboard/1-e-commerce-insights";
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

  /** Names the dashboard that was handed over when the page first rendered, which is the one the real page loads. */
  function DashboardPage() {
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
  }

  /** Renders only the app's entity ID routes, with a stand-in for the dashboard page. */
  function setup({ initialRoute }: SetupOpts) {
    setupDashboardByEntityIdEndpoint(DASHBOARD);

    const { router, store } = renderRoutes(
      () => [
        ...getEntityIdRoutes(),
        { path: "dashboard/:slug", element: <DashboardPage /> },
        { path: "dashboard/:slug/move", element: <DashboardPage /> },
        { path: "*", element: <div>destination</div> },
      ],
      { initialRoute },
    );
    return { router, store };
  }

  it("opens the dashboard by the entity_id in the path", async () => {
    const { router } = setup({
      initialRoute: `/dashboard/entity/${DASHBOARD_EID}`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe(`${DASHBOARD_PATH}`),
    );
    expect(await screen.findByText("dashboard app")).toBeInTheDocument();
  });

  it("loads the dashboard itself and does not ask for a translation of its entity_id", async () => {
    const { router } = setup({
      initialRoute: `/dashboard/entity/${DASHBOARD_EID}?tab=${TAB_EID}#scrollTo=${DASHCARD_EID}`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe(`${DASHBOARD_PATH}`),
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

  it("hands the dashboard over when the router opens another spelling of the address", async () => {
    const { router } = setup({
      initialRoute: `/dashboard/entity/${DASHBOARD_EID}//move`,
    });

    expect(
      await screen.findByText(`handed over: ${DASHBOARD.name}`),
    ).toBeInTheDocument();
    expect(router?.location.pathname).toBe(`${DASHBOARD_PATH}/move`);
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

  it("does not hand the dashboard over to a later visit when the address it redirects to has no dashboard page", async () => {
    const { router } = setup({
      initialRoute: `/dashboard/entity/${DASHBOARD_EID}/no-such-page`,
    });
    expect(await screen.findByText("destination")).toBeInTheDocument();
    expect(router?.location.pathname).toBe(`${DASHBOARD_PATH}/no-such-page`);

    act(() => {
      router?.navigate(`/dashboard/${DASHBOARD_ID}`);
    });

    expect(await screen.findByText("dashboard app")).toBeInTheDocument();
    expect(
      screen.queryByText(`handed over: ${DASHBOARD.name}`),
    ).not.toBeInTheDocument();
  });

  it("caches the dashboard under its numeric ID", async () => {
    const { router, store } = setup({
      initialRoute: `/dashboard/entity/${DASHBOARD_EID}`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe(`${DASHBOARD_PATH}`),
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
      expect(router?.location.pathname).toBe(`${DASHBOARD_PATH}/move`),
    );
    expect(router?.location.search).toBe(`?category=Gizmo&tab=${TAB_ID}`);
  });

  it.each([
    {
      initialRoute: `/dashboard/entity/${DASHBOARD_EID}/move`,
      expectedPathname: `${DASHBOARD_PATH}/move`,
    },
    {
      initialRoute: `/dashboard/entity/${DASHBOARD_EID}/entity/anything/move`,
      expectedPathname: `${DASHBOARD_PATH}/entity/anything/move`,
    },
    {
      initialRoute: `/dashboard/%65ntity/${DASHBOARD_EID}/move`,
      expectedPathname: `${DASHBOARD_PATH}/move`,
    },
    {
      initialRoute: `/dashboard/%65ntity/${DASHBOARD_EID}/entity/anything/move`,
      expectedPathname: `${DASHBOARD_PATH}/entity/anything/move`,
    },
  ])(
    "opens the dashboard and keeps the sub-path for $initialRoute",
    async ({ initialRoute, expectedPathname }) => {
      const { router } = setup({ initialRoute });

      await waitFor(() =>
        expect(router?.location.pathname).toBe(expectedPathname),
      );
    },
  );

  it("swaps the tab and the scrollTo dashcard entity_ids for their numeric ids", async () => {
    const { router } = setup({
      initialRoute: `/dashboard/entity/${DASHBOARD_EID}?tab=${TAB_EID}#scrollTo=${DASHCARD_EID}`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe(`${DASHBOARD_PATH}`),
    );
    expect(router?.location.search).toBe(`?tab=${TAB_ID}`);
    expect(router?.location.hash).toBe(`#scrollTo=${DASHCARD_ID}`);
  });

  it("keeps a numeric tab id as it is", async () => {
    const { router } = setup({
      initialRoute: `/dashboard/entity/${DASHBOARD_EID}?tab=${TAB_ID}`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe(`${DASHBOARD_PATH}`),
    );
    expect(router?.location.search).toBe(`?tab=${TAB_ID}`);
  });

  it("swaps only the tab parameter when another parameter holds the same entity_id", async () => {
    const { router } = setup({
      initialRoute: `/dashboard/entity/${DASHBOARD_EID}?note=${TAB_EID}&tab=${TAB_EID}`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe(`${DASHBOARD_PATH}`),
    );
    expect(router?.location.search).toBe(`?note=${TAB_EID}&tab=${TAB_ID}`);
  });

  it("swaps a tab entity_id that is percent-encoded in the address", async () => {
    const encodedTabEid = TAB_EID.replace("-", "%2D");
    const { router } = setup({
      initialRoute: `/dashboard/entity/${DASHBOARD_EID}?tab=${encodedTabEid}`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe(`${DASHBOARD_PATH}`),
    );
    expect(router?.location.search).toBe(`?tab=${TAB_ID}`);
  });

  it("drops a scrollTo entity_id that doesn't exist and keeps the rest of the hash", async () => {
    const { router } = setup({
      initialRoute: `/dashboard/entity/${DASHBOARD_EID}#scrollTo=${UNKNOWN_DASHCARD_EID}&fullscreen`,
    });

    expect(await screen.findByText("dashboard app")).toBeInTheDocument();
    expect(router?.location.pathname).toBe(`${DASHBOARD_PATH}`);
    expect(router?.location.hash).toBe("#fullscreen");
  });

  it("keeps a hash without entity_ids as it is", async () => {
    const { router } = setup({
      initialRoute: `/dashboard/entity/${DASHBOARD_EID}#scrollTo=${DASHCARD_ID}&refresh=60`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe(`${DASHBOARD_PATH}`),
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
const DOCUMENT_PATH = "/document/7-quarterly-planning-notes";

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
    const documentId = extractEntityId(id);
    const { data: document } = useGetDocumentQuery(
      documentId != null ? { id: documentId } : skipToken,
    );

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
        expect(router?.location.pathname).toBe(DOCUMENT_PATH),
      );
      expect(await screen.findByText(DOCUMENT.name)).toBeInTheDocument();
    });

    it("keeps the sub-path, the query string and the hash", async () => {
      setupDocumentByEntityIdEndpoint(DOCUMENT_ENTITY_ID, DOCUMENT);
      const { router } = setup({
        initialRoute: `${DOCUMENT_ENTITY_ID_ROUTE}/comments/all?logo=false#section-2`,
      });

      await waitFor(() =>
        expect(router?.location.pathname).toBe(`${DOCUMENT_PATH}/comments/all`),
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
          expect(router?.location.pathname).toBe(`${DOCUMENT_PATH}/${subPath}`),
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
        expect(router?.location.pathname).toBe(DOCUMENT_PATH),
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
        expect(router?.location.pathname).toBe(DOCUMENT_PATH),
      );
    });

    it("opens the entity when another address of it is opened while its request is on its way", async () => {
      const response = defer<Document>();
      setupDocumentByEntityIdEndpoint(DOCUMENT_ENTITY_ID, response.promise);
      const { router, store } = setup({
        initialRoute: DOCUMENT_ENTITY_ID_ROUTE,
      });
      // The app shows its error page in place of the redirect as soon as an error is reported.
      const reportedErrors: unknown[] = [];
      store.subscribe(() => {
        const { errorPage } = store.getState().app;
        if (errorPage) {
          reportedErrors.push(errorPage);
        }
      });
      await waitFor(() =>
        expect(
          fetchMock.callHistory.calls(
            `path:/api/document/${DOCUMENT_ENTITY_ID}`,
          ),
        ).toHaveLength(1),
      );

      act(() => {
        router?.navigate(`${DOCUMENT_ENTITY_ID_ROUTE}/comments`);
      });
      response.resolve(DOCUMENT);

      await waitFor(() =>
        expect(router?.location.pathname).toBe(`${DOCUMENT_PATH}/comments`),
      );
      expect(reportedErrors).toHaveLength(0);
    });

    it("does not overwrite a newer copy under the numeric ID with a late answer by entity ID", async () => {
      const renamedDocument = { ...DOCUMENT, name: "Annual planning notes" };
      const lateResponse = defer<Document>();
      fetchMock.removeRoutes();
      setupDocumentEndpoints(renamedDocument);
      setupDocumentByEntityIdEndpoint(DOCUMENT_ENTITY_ID, lateResponse.promise);
      const { router, store } = setup({
        initialRoute: DOCUMENT_ENTITY_ID_ROUTE,
      });
      await waitFor(() =>
        expect(
          fetchMock.callHistory.calls(
            `path:/api/document/${DOCUMENT_ENTITY_ID}`,
          ),
        ).toHaveLength(1),
      );

      act(() => {
        router?.navigate("/start");
      });
      act(() => {
        router?.navigate(`/document/${DOCUMENT.id}`);
      });
      expect(await screen.findByText(renamedDocument.name)).toBeInTheDocument();

      lateResponse.resolve(DOCUMENT);
      await act(() => fetchMock.callHistory.flush(true));
      await act(async () => {
        await new Promise((resolve) => setTimeout(resolve, 0));
      });

      expect(
        documentApi.endpoints.getDocument.select({ id: DOCUMENT.id })(
          store.getState(),
        ).data?.name,
      ).toBe(renamedDocument.name);
      expect(screen.getByText(renamedDocument.name)).toBeInTheDocument();
    });
  });

  it("opens a snippet by its entity ID and caches it under its numeric ID", async () => {
    setupNativeQuerySnippetByEntityIdEndpoint(SNIPPET);
    const { router, store } = setup({
      initialRoute: `/snippet/entity/${SNIPPET.entity_id}`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe(
        "/data-studio/snippets/7-active-customers-filter",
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
        "/data-studio/transforms/7-revenue-by-category",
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
        "/collection/5-marketing/timelines/7-marketing-campaigns",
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
      expect(router?.location.pathname).toBe(
        "/collection/root/timelines/7-product-launches",
      ),
    );
  });

  it("opens a timeline event by its entity ID, with the timeline its response includes, and caches it under its numeric ID", async () => {
    const entityId = createMockEntityId("iqD6mVK_mGnL8t2b-Jgd_");
    const event = createMockTimelineEvent({
      id: 9,
      timeline_id: 7,
      name: "Black Friday sale",
      timeline: createMockTimeline({
        id: 7,
        name: "Marketing campaigns",
        collection_id: 5,
        collection: createMockCollection({ id: 5, name: "Marketing" }),
      }),
    });
    setupTimelineEventByEntityIdEndpoint(entityId, event);
    const { router, store } = setup({
      initialRoute: `/timeline-event/entity/${entityId}`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe(
        "/collection/5-marketing/timelines/7-marketing-campaigns/events/9-black-friday-sale/edit",
      ),
    );
    const cachedEvent = timelineEventApi.endpoints.getTimelineEvent.select(
      event.id,
    )(store.getState());
    expect(cachedEvent.data).toEqual(event);
    expect(fetchMock.callHistory.calls("path:/api/timeline/7")).toHaveLength(0);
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
        timeline: createMockTimeline({
          id: 7,
          name: "Marketing campaigns",
          collection_id: 5,
          collection: createMockCollection({
            id: 5,
            name: "Marketing",
            can_write: canWrite,
          }),
        }),
      });
      setupTimelineEventByEntityIdEndpoint(entityId, event);
      const { router } = setup({
        initialRoute: `/timeline-event/entity/${entityId}`,
      });

      await waitFor(() =>
        expect(router?.location.pathname).toBe(
          "/collection/5-marketing/timelines/7-marketing-campaigns",
        ),
      );
    },
  );

  it.each([
    {
      name: "an event that opens in its edit form",
      isArchived: false,
      expectedPathname:
        "/collection/5-marketing/timelines/7-marketing-campaigns/events/9-black-friday-sale/edit",
    },
    {
      name: "an event that opens in its timeline",
      isArchived: true,
      expectedPathname:
        "/collection/5-marketing/timelines/7-marketing-campaigns",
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
        timeline: createMockTimeline({
          id: 7,
          name: "Marketing campaigns",
          collection_id: 5,
          collection: createMockCollection({ id: 5, name: "Marketing" }),
        }),
      });
      setupTimelineEventByEntityIdEndpoint(entityId, event);
      const { router } = setup({
        initialRoute: `/timeline-event/entity/${entityId}/move?source=email`,
      });

      await waitFor(() =>
        expect(router?.location.pathname).toBe(expectedPathname),
      );
      expect(router?.location.search).toBe("?source=email");
    },
  );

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
      expect(router?.location.pathname).toBe(
        "/data-studio/actions/7-reset-order-total",
      ),
    );
    const cached = actionApi.endpoints.getAction.select({ id: action.id })(
      store.getState(),
    );
    expect(cached.data).toEqual(action);
  });

  it("opens a segment by its entity ID, with the table its response includes, and caches it under its numeric ID", async () => {
    const entityId = createMockEntityId("0FOcxxBpOwgzlF7888IJn");
    const table = createMockTable({ id: 9, db_id: 3, schema: "public" });
    const segment = createMockSegment({
      id: 7,
      name: "Large orders",
      table_id: table.id,
      table,
    });
    setupSegmentByEntityIdEndpoint(entityId, segment);
    const { router, store } = setup({
      initialRoute: `/segment/entity/${entityId}`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe(
        "/data-studio/data/database/3/schema/3:public/table/9/segments/7-large-orders",
      ),
    );
    const cached = segmentApi.endpoints.getSegment.select(segment.id)(
      store.getState(),
    );
    expect(cached.data).toEqual(segment);
    expect(
      fetchMock.callHistory.calls(`path:/api/table/${table.id}/query_metadata`),
    ).toHaveLength(0);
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
        expect(router?.location.pathname).toBe("/collection/5-marketing"),
      );
    });

    it("opens a route whose address needs more than the entity's own id", async () => {
      const entityId = createMockEntityId("0FOcxxBpOwgzlF7888IJn");
      const table = createMockTable({ id: 9, db_id: 3, schema: "public" });
      const segment = createMockSegment({
        id: 7,
        name: "Large orders",
        table_id: table.id,
        table,
      });
      setupSegmentByEntityIdEndpoint(entityId, segment);
      const { router } = await setupOnNotFound();

      act(() => {
        router?.navigate(`/segment/entity/${entityId}`);
      });

      await waitFor(() =>
        expect(router?.location.pathname).toBe(
          "/data-studio/data/database/3/schema/3:public/table/9/segments/7-large-orders",
        ),
      );
    });
  });

  it("opens a measure by its entity ID, with the table its response includes, and caches it under its numeric ID", async () => {
    const entityId = createMockEntityId("Tbhlw5PiFlq74KKxlpw5o");
    const table = createMockTable({ id: 9, db_id: 3, schema: "public" });
    const measure = createMockMeasure({
      id: 7,
      name: "Total revenue",
      table_id: table.id,
      table,
    });
    setupMeasureByEntityIdEndpoint(entityId, measure);
    const { router, store } = setup({
      initialRoute: `/measure/entity/${entityId}`,
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe(
        "/data-studio/data/database/3/schema/3:public/table/9/measures/7-total-revenue",
      ),
    );
    const cached = measureApi.endpoints.getMeasure.select(measure.id)(
      store.getState(),
    );
    expect(cached.data).toEqual(measure);
    expect(
      fetchMock.callHistory.calls(`path:/api/table/${table.id}/query_metadata`),
    ).toHaveLength(0);
  });

  const ENTITY_ID_WITHOUT_ADDRESS = createMockEntityId("Zr1cXo8nPq5-TfU3wVbKe");

  it.each([
    {
      name: "a segment whose response has no table",
      route: "segment",
      setupEndpoint: () =>
        setupSegmentByEntityIdEndpoint(
          ENTITY_ID_WITHOUT_ADDRESS,
          createMockSegment({ id: 7, name: "Large orders" }),
        ),
    },
    {
      name: "a measure whose response has no table",
      route: "measure",
      setupEndpoint: () =>
        setupMeasureByEntityIdEndpoint(
          ENTITY_ID_WITHOUT_ADDRESS,
          createMockMeasure({ id: 7, name: "Total revenue" }),
        ),
    },
    {
      name: "a timeline event whose response has no timeline",
      route: "timeline-event",
      setupEndpoint: () =>
        setupTimelineEventByEntityIdEndpoint(
          ENTITY_ID_WITHOUT_ADDRESS,
          createMockTimelineEvent({
            id: 9,
            timeline_id: 7,
            name: "Black Friday sale",
          }),
        ),
    },
  ])("shows the not found page for $name", async ({ route, setupEndpoint }) => {
    setupEndpoint();
    const { router } = setup({
      initialRoute: `/${route}/entity/${ENTITY_ID_WITHOUT_ADDRESS}`,
    });

    expect(
      await screen.findByText("We're a little lost..."),
    ).toBeInTheDocument();
    expect(router?.location.pathname).toBe(
      `/${route}/entity/${ENTITY_ID_WITHOUT_ADDRESS}`,
    );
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
      expect(router?.location.pathname).toBe(
        "/question/7-aerodynamic-copper-knife-trend/notebook",
      ),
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
        expect(router?.location.pathname).toBe(
          "/question/7-aerodynamic-copper-knife-trend/notebook",
        ),
      );
    },
  );

  describe("question deep links", () => {
    const CARD = createMockCard({
      id: 12,
      entity_id: createMockEntityId("wvy0RDfFnzqhjvS6lUsVU"),
    });
    const OTHER_CARD = createMockCard({
      id: 7,
      entity_id: createMockEntityId("C2xb1oSn8NYuYaMbTZJJx"),
    });

    it.each([
      { suffix: "", card: OTHER_CARD },
      { suffix: "/notebook", card: OTHER_CARD },
      { suffix: "/notebook", card: CARD },
    ])(
      "redirects /question/entity/<entity id>$suffix to /question/<id>$suffix",
      async ({ suffix, card }) => {
        setupCardByEntityIdEndpoints(card);
        const { router } = setup({
          initialRoute: `/question/entity/${card.entity_id}${suffix}`,
        });

        await waitFor(() =>
          expect(router?.location.pathname).toBe(
            `/question/${card.id}-question${suffix}`,
          ),
        );
        expect(await screen.findByText("destination")).toBeInTheDocument();
        expect(
          fetchMock.callHistory.calls(`path:/api/card/${card.entity_id}`),
        ).toHaveLength(1);
      },
    );

    it("has the card under its numeric ID at the moment the address changes", async () => {
      setupCardByEntityIdEndpoints(CARD);
      const { router, store } = setup({ initialRoute: "/start" });
      // The query builder reads the cache once, and a copy that is still being written gives it no card.
      const statusesOnThePage: string[] = [];
      store.subscribe(() => {
        if (router?.location.pathname === `/question/${CARD.id}-question`) {
          const { status } = cardApi.endpoints.getCard.select({ id: CARD.id })(
            store.getState(),
          );
          statusesOnThePage.push(status);
        }
      });

      act(() => {
        router?.navigate(`/question/entity/${CARD.entity_id}`);
      });
      await waitFor(() =>
        expect(router?.location.pathname).toBe(`/question/${CARD.id}-question`),
      );

      expect(statusesOnThePage[0]).toBe("fulfilled");
    });
  });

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
      expect(router?.location.pathname).toBe(
        "/collection/5-marketing/timelines",
      ),
    );
    const cached = collectionApi.endpoints.getCollection.select({
      id: collection.id,
    })(store.getState());
    expect(cached.data).toEqual(collection);
    expect(
      fetchMock.callHistory.calls("path:/api/eid-translation/translate"),
    ).toHaveLength(0);
  });

  it.each([
    ["trash", /^\/collection\/5(-[^/]*)?\/timelines$/],
    [undefined, /^\/collection\/5-marketing\/timelines$/],
  ] as const)(
    "redirects collection sub-path of type %s by entity ID to routed path",
    async (type, expectedPath) => {
      const entityId = createMockEntityId("HyB3nRtqb7pBPhFG26evI");
      const collection = createMockCollection({
        id: 5,
        name: "Marketing",
        entity_id: entityId,
        ...(type ? { type } : {}),
      });
      setupCollectionByEntityIdEndpoint(entityId, collection);
      const { router } = setup({
        initialRoute: `/collection/entity/${entityId}/timelines`,
      });

      await waitFor(() =>
        expect(router?.location.pathname).toMatch(expectedPath),
      );
    },
  );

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

    await waitFor(() =>
      expect(router?.location.pathname).toBe("/metric/7-number-of-orders"),
    );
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

  it("requests the card again and opens it as it is now when the same address is opened again", async () => {
    const model = createMockCard({
      id: 7,
      name: "Orders + People",
      type: "model",
      entity_id: createMockEntityId("_GiVL6zYmsnBb1oqLCp4u"),
    });
    setupCardByEntityIdEndpoints(model);
    const { router } = setup({
      initialRoute: `/model/entity/${model.entity_id}/query`,
    });
    await waitFor(() =>
      expect(router?.location.pathname).toBe("/model/7-orders-people/query"),
    );
    fetchMock.removeRoutes();
    setupCardByEntityIdEndpoints({
      ...model,
      type: "question",
      name: "Order lines",
    });

    act(() => {
      router?.navigate("/start");
    });
    expect(await screen.findByText("start page")).toBeInTheDocument();
    act(() => {
      router?.navigate(`/model/entity/${model.entity_id}/query`);
    });

    await waitFor(() =>
      expect(router?.location.pathname).toBe("/question/7-order-lines"),
    );
    expect(
      fetchMock.callHistory.calls(`path:/api/card/${model.entity_id}`),
    ).toHaveLength(2);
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
});

describe("the dashboard page behind its entity ID route", () => {
  const DATABASE = createMockDatabase();
  const DASHBOARD = createMockDashboard({
    id: 1,
    name: "E-commerce insights",
    entity_id: createMockEntityId("xBLdW9FsgRuB2HGhWiBa_"),
  });
  const DASHBOARD_ENTITY_ID_ROUTE = `/dashboard/entity/${DASHBOARD.entity_id}`;

  /** Mounts the dashboard page one render after its route, once the redirect is gone. */
  function LateDashboardApp() {
    const [isMounted, setIsMounted] = useState(false);
    useEffect(() => setIsMounted(true), []);

    return isMounted ? <DashboardApp /> : null;
  }

  type SetupOpts = {
    isPageMountedLate?: boolean;
  };

  /** Renders the entity ID routes with the real dashboard page behind them. */
  function setup({ isPageMountedLate = false }: SetupOpts = {}) {
    setupDashboardByEntityIdEndpoint(DASHBOARD);
    setupDashboardEndpoints(DASHBOARD);
    setupDashboardQueryMetadataEndpoint(
      DASHBOARD,
      createMockDashboardQueryMetadata({ databases: [DATABASE] }),
    );
    setupNotificationChannelsEndpoints({});
    setupDatabasesEndpoints([DATABASE]);
    setupCollectionsEndpoints({ collections: [] });
    setupCollectionItemsEndpoint({
      collection: createMockCollection(),
      collectionItems: [],
    });
    setupSearchEndpoints([]);
    setupCardsEndpoints([]);
    setupTableEndpoints(createMockTable());
    setupBookmarksEndpoints([]);
    setupActionsEndpoints([]);

    const { router } = renderRoutes(
      () => [
        ...getEntityIdRoutes(),
        { path: "start", element: <div>start page</div> },
        {
          path: "dashboard/:slug",
          element: (
            <main>
              <link rel="icon" />
              {isPageMountedLate ? <LateDashboardApp /> : <DashboardApp />}
            </main>
          ),
        },
      ],
      {
        initialRoute: DASHBOARD_ENTITY_ID_ROUTE,
        storeInitialState: {
          currentUser: createMockUser(),
          entities: createMockEntitiesState({ databases: [DATABASE] }),
          settings: mockSettings({ "site-url": "http://localhost:3000" }),
        },
      },
    );

    return { router };
  }

  it("shows the dashboard after the one request the redirect made", async () => {
    const { router } = setup();

    expect(await screen.findByDisplayValue(DASHBOARD.name)).toBeInTheDocument();
    await waitForDashboardToLoad();
    expect(router?.location.pathname).toBe("/dashboard/1-e-commerce-insights");
    expect(
      fetchMock.callHistory.calls(`path:/api/dashboard/${DASHBOARD.entity_id}`),
    ).toHaveLength(1);
    expect(
      fetchMock.callHistory.calls(`path:/api/dashboard/${DASHBOARD.id}`),
    ).toHaveLength(0);
  });

  it("shows the dashboard without another request when the page mounts after the redirect is gone", async () => {
    setup({ isPageMountedLate: true });

    expect(await screen.findByDisplayValue(DASHBOARD.name)).toBeInTheDocument();
    await waitForDashboardToLoad();
    expect(
      fetchMock.callHistory.calls(`path:/api/dashboard/${DASHBOARD.entity_id}`),
    ).toHaveLength(1);
    expect(
      fetchMock.callHistory.calls(`path:/api/dashboard/${DASHBOARD.id}`),
    ).toHaveLength(0);
  });

  it("requests the dashboard once more when the entity address is opened again", async () => {
    const { router } = setup();
    expect(await screen.findByDisplayValue(DASHBOARD.name)).toBeInTheDocument();
    await waitForDashboardToLoad();

    act(() => {
      router?.navigate("/start");
    });
    act(() => {
      router?.navigate(DASHBOARD_ENTITY_ID_ROUTE);
    });

    expect(await screen.findByDisplayValue(DASHBOARD.name)).toBeInTheDocument();
    await waitForDashboardToLoad();
    expect(
      fetchMock.callHistory.calls(`path:/api/dashboard/${DASHBOARD.entity_id}`),
    ).toHaveLength(2);
    expect(
      fetchMock.callHistory.calls(`path:/api/dashboard/${DASHBOARD.id}`),
    ).toHaveLength(0);
  });
});
