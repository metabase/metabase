import fetchMock from "fetch-mock";

import {
  setupCollectionByIdEndpoint,
  setupDashboardEndpoints,
  setupDashboardQueryMetadataEndpoint,
  setupDatabasesEndpoints,
  setupLastDownloadFormatEndpoints,
} from "__support__/server-mocks";
import {
  act,
  mockGetBoundingClientRect,
  renderWithProviders,
  waitFor,
} from "__support__/ui";
import { markCardAsSlow } from "metabase/dashboard/actions";
import * as DashCardVizModule from "metabase/dashboard/components/DashCard/DashCardVisualization";
import { Dashboard } from "metabase/dashboard/components/Dashboard/Dashboard";
import * as GridLayoutModule from "metabase/dashboard/components/grid/GridLayout";
import { DashboardContextProvider } from "metabase/dashboard/context";
import { registerDashboardVisualizations } from "metabase/dashboard/visualizations/register";
import { defer } from "metabase/utils/promise";
import { registerVisualizations } from "metabase/visualizations/register";
import type { Card, DashboardCard, Dataset } from "metabase-types/api";
import {
  createMockCard,
  createMockCollection,
  createMockDashboard,
  createMockDashboardCard,
  createMockDashboardQueryMetadata,
  createMockDataset,
  createMockDatasetData,
  createMockNumericColumn,
} from "metabase-types/api/mocks";
import { createSampleDatabase } from "metabase-types/api/mocks/presets";

registerVisualizations();
registerDashboardVisualizations();

const CARD_COUNT = 20;
const DASHBOARD_ID = 100;

function makeCard(index: number): Card {
  return createMockCard({
    id: index + 1,
    name: `Card ${index + 1}`,
    display: "scalar",
    dashboard_id: DASHBOARD_ID,
  });
}

function makeDashcard(index: number, card: Card): DashboardCard {
  return createMockDashboardCard({
    id: 1000 + index + 1,
    dashboard_id: DASHBOARD_ID,
    card,
    card_id: card.id,
    row: Math.floor(index / 4) * 4,
    col: (index % 4) * 6,
    size_x: 6,
    size_y: 4,
  });
}

interface SetupOpts {
  cardCount?: number;
}

async function setup({ cardCount = CARD_COUNT }: SetupOpts = {}) {
  mockGetBoundingClientRect({ width: 1200, height: 800 });

  const cards = Array.from({ length: cardCount }, (_, i) => makeCard(i));
  const dashcards = cards.map((card, i) => makeDashcard(i, card));
  const dashboard = createMockDashboard({
    id: DASHBOARD_ID,
    name: "Multi-Card Dashboard",
    dashcards,
  });

  setupDatabasesEndpoints([createSampleDatabase()]);
  setupDashboardEndpoints(dashboard);
  setupDashboardQueryMetadataEndpoint(
    dashboard,
    createMockDashboardQueryMetadata(),
  );
  setupLastDownloadFormatEndpoints();
  setupCollectionByIdEndpoint({
    collections: [createMockCollection({ id: "root" })],
  });
  fetchMock.get("path:/api/pulse/form_input", { channels: {} });

  let startedQueries = 0;
  const deferreds = dashcards.map((dc) => {
    const deferred = defer<Dataset>();
    fetchMock.post(
      `path:/api/dashboard/${DASHBOARD_ID}/dashcard/${dc.id}/card/${dc.card_id}/query`,
      () => {
        startedQueries += 1;
        return deferred.promise;
      },
    );
    return { dc, deferred };
  });

  const renderedDashCardIds: number[] = [];
  let gridLayoutRenders = 0;

  const origDashCardViz = DashCardVizModule.DashCardVisualization;
  jest
    .spyOn(DashCardVizModule, "DashCardVisualization")
    .mockImplementation((props) => {
      renderedDashCardIds.push(props.dashcard.id);
      return origDashCardViz(props);
    });

  const origGridLayout = GridLayoutModule.GridLayout;
  jest.spyOn(GridLayoutModule, "GridLayout").mockImplementation((props) => {
    gridLayoutRenders += 1;
    return origGridLayout(props);
  });

  const { store } = renderWithProviders(
    <DashboardContextProvider
      dashboardId={DASHBOARD_ID}
      navigateToNewCardFromDashboard={null}
    >
      <Dashboard />
    </DashboardContextProvider>,
    {
      withRouter: true,
      withDND: true,
    },
  );

  await waitFor(() => {
    expect(startedQueries).toBeGreaterThanOrEqual(Math.min(5, cardCount));
  });

  return {
    cards,
    dashcards,
    deferreds,
    store,
    resetCounters: () => {
      renderedDashCardIds.length = 0;
      gridLayoutRenders = 0;
    },
    getCounts: () => ({
      gridLayoutRenders,
      renderedDashCardIds: [...renderedDashCardIds],
    }),
  };
}

describe("Dashboard render isolation during card loading", () => {
  it("does not re-render GridLayout on every card completion or re-render unaffected cards when one card becomes slow", async () => {
    const { cards, dashcards, deferreds, store, resetCounters, getCounts } =
      await setup();

    resetCounters();

    for (let i = 0; i < deferreds.length; i += 1) {
      const { deferred } = deferreds[i];
      await act(async () => {
        deferred.resolve(
          createMockDataset({
            data: createMockDatasetData({
              cols: [createMockNumericColumn({ name: "count" })],
              rows: [[i + 1]],
            }),
            status: "completed",
          }),
        );
        await Promise.resolve();
      });
    }

    const afterCompletions = getCounts();
    // GridLayout should not re-render once per card completion (was 22 before fix).
    expect(afterCompletions.gridLayoutRenders).toBeLessThanOrEqual(1);

    resetCounters();

    await act(async () => {
      store.dispatch(markCardAsSlow(cards[0]));
    });

    const afterSlowCard = getCounts();
    expect(afterSlowCard.gridLayoutRenders).toBe(0);
    expect(afterSlowCard.renderedDashCardIds).toEqual([dashcards[0].id]);
  });
});
