import {
  setupAdhocQueryEndpoint,
  setupCardQueriesEndpoint,
  setupCardQueryEndpoints,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  within,
} from "__support__/ui";
import { defer } from "metabase/utils/promise";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type { Card, CardId, Dataset } from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDataset,
  createMockDatasetData,
  createMockNumericColumn,
} from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  SAMPLE_DB_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import {
  MetricCardVisualization,
  OverviewVisualization,
} from "./OverviewVisualization";

registerVisualizations();

const SAMPLE_DB = createSampleDatabase();

const ORDERS_QUERY = Lib.createTestJsQuery(SAMPLE_PROVIDER, {
  stages: [{ source: { type: "table", id: ORDERS_ID } }],
});

const TABLE_DATASET = createMockDataset({
  data: createMockDatasetData({
    cols: [
      createMockNumericColumn({ name: "ID", display_name: "ID" }),
      createMockColumn({
        name: "PRODUCT",
        display_name: "Product",
        base_type: "type/Text",
      }),
    ],
    rows: [[1, "Widget"]],
  }),
});

function createAdhocCard(): Card {
  return createMockCard({
    id: undefined,
    database_id: SAMPLE_DB_ID,
    table_id: ORDERS_ID,
    display: "table",
    dataset_query: ORDERS_QUERY,
  });
}

function createSavedCard(id: CardId): Card {
  return createMockCard({
    id,
    name: `Saved question ${id}`,
    database_id: SAMPLE_DB_ID,
    table_id: ORDERS_ID,
    display: "table",
    dataset_query: ORDERS_QUERY,
  });
}

type OverviewSetupOpts = {
  card: Card;
};

function setupOverview({ card }: OverviewSetupOpts) {
  mockGetBoundingClientRect();
  return renderWithProviders(<OverviewVisualization card={card} />, {
    storeInitialState: createMockState({
      entities: createMockEntitiesState({ databases: [SAMPLE_DB] }),
    }),
  });
}

type MetricCardSetupOpts = {
  card?: Card;
  data: Dataset | undefined;
  error?: unknown;
  isLoading?: boolean;
};

function setupMetricCard({
  card = createSavedCard(42),
  data,
  error,
  isLoading = false,
}: MetricCardSetupOpts) {
  mockGetBoundingClientRect();
  return renderWithProviders(
    <MetricCardVisualization
      card={card}
      data={data}
      error={error}
      isLoading={isLoading}
    />,
    {
      storeInitialState: createMockState({
        entities: createMockEntitiesState({ databases: [SAMPLE_DB] }),
      }),
    },
  );
}

describe("OverviewVisualization", () => {
  it("renders a visible error alert when an adhoc query fails with an HTTP error", async () => {
    setupAdhocQueryEndpoint(
      new Response(JSON.stringify({ message: "Database connection failed" }), {
        status: 500,
        headers: { "Content-Type": "application/json" },
      }),
    );

    setupOverview({ card: createAdhocCard() });

    const alert = await screen.findByRole("alert");
    expect(
      within(alert).getByText("There was a problem with this query"),
    ).toBeInTheDocument();
    expect(
      within(alert).getByText("Database connection failed"),
    ).toBeInTheDocument();
  });

  it("renders a visible error alert when a saved question query fails with an HTTP error", async () => {
    const card = createSavedCard(102);
    const { getRequests } = setupCardQueriesEndpoint(() => 500);

    setupOverview({ card });

    const alert = await screen.findByRole("alert");
    expect(
      within(alert).getByText("There was a problem with this query"),
    ).toBeInTheDocument();
    expect(
      within(alert).getByText("An error occurred while running this query."),
    ).toBeInTheDocument();
    expect(getRequests()).toHaveLength(1);
  });

  it("surfaces the new card's error instead of stale data when switching cards", async () => {
    const okCard = createSavedCard(201);
    const failingCard = createSavedCard(202);
    const pendingFailure = defer<Dataset>();
    setupCardQueryEndpoints(okCard, TABLE_DATASET);
    setupCardQueryEndpoints(failingCard, pendingFailure.promise);

    const { rerender } = setupOverview({ card: okCard });
    expect(await screen.findByText("Widget")).toBeInTheDocument();

    rerender(<OverviewVisualization card={failingCard} />);

    expect(await screen.findByText("Doing science...")).toBeInTheDocument();
    expect(screen.queryByText("Widget")).not.toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();

    pendingFailure.reject(new Error("Card query failed"));

    const alert = await screen.findByRole("alert");
    expect(
      within(alert).getByText("There was a problem with this query"),
    ).toBeInTheDocument();
    expect(screen.queryByText("Widget")).not.toBeInTheDocument();
    expect(screen.queryByText("Doing science...")).not.toBeInTheDocument();
  });
});

describe("MetricCardVisualization", () => {
  it("renders data.error via VisualizationError when dataset status is failed", async () => {
    setupMetricCard({
      data: createMockDataset({
        status: "failed",
        error: "Syntax error in SQL query",
      }),
    });

    expect(
      await screen.findByText("Syntax error in SQL query"),
    ).toBeInTheDocument();
  });

  it("prefers data.error over a transport error when both are present", async () => {
    setupMetricCard({
      data: createMockDataset({
        status: "failed",
        error: "Syntax error in SQL query",
      }),
      error: { message: "Gateway timeout" },
    });

    expect(
      await screen.findByText("Syntax error in SQL query"),
    ).toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(screen.queryByText("Gateway timeout")).not.toBeInTheDocument();
  });
});
