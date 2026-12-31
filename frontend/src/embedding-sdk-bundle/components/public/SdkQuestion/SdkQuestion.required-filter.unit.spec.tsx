import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupAdhocPivotQueryEndpoint,
  setupAdhocQueryDownloadEndpoint,
  setupAdhocQueryMetadataEndpoint,
  setupCardDataset,
  setupCardEndpoints,
  setupCardPivotQueryEndpoint,
  setupCardQueryDownloadEndpoint,
  setupCardQueryEndpoints,
  setupCardQueryMetadataEndpoint,
  setupCollectionByIdEndpoint,
  setupDatabaseEndpoints,
  setupLastDownloadFormatEndpoints,
} from "__support__/server-mocks";
import { mockGetBoundingClientRect, screen, within } from "__support__/ui";
import { StaticQuestion } from "embedding-sdk-bundle/components/public/StaticQuestion";
import { renderWithSDKProviders } from "embedding-sdk-bundle/test/__support__/ui";
import { createMockSdkConfig } from "embedding-sdk-bundle/test/mocks/config";
import { setupSdkState } from "embedding-sdk-bundle/test/server-mocks/sdk-init";
import {
  AFTER_RULE,
  createRequiredFilterFixture,
} from "metabase/querying/required-filter/test-utils";
import * as Lib from "metabase-lib";
import type { Table } from "metabase-types/api";
import {
  createMockCard,
  createMockCardQueryMetadata,
  createMockCollection,
  createMockColumn,
  createMockDataset,
  createMockDatasetData,
  createMockUnsavedCard,
  createMockUser,
} from "metabase-types/api/mocks";

import { SdkQuestion } from "./SdkQuestion";

const BLOCKED_MESSAGE = "Add a filter on Created At to run this question";

const TEST_DATASET = createMockDataset({
  data: createMockDatasetData({
    cols: [createMockColumn({ name: "NAME", display_name: "Name" })],
    rows: [["Test Row"]],
  }),
});

interface SetupOpts {
  autoRunQueries: boolean;
  tableOpts?: Partial<Table>;
  withDefaultFilter?: boolean;
}

const setup = ({
  autoRunQueries,
  tableOpts,
  withDefaultFilter = false,
}: SetupOpts) => {
  const { database, tableQuery, defaultedQuery } = createRequiredFilterFixture({
    default_segment_id: null,
    ...tableOpts,
  });
  const testDb = { ...database, auto_run_queries: autoRunQueries };
  const { state } = setupSdkState({ currentUser: createMockUser() });

  setupAdhocQueryMetadataEndpoint(
    createMockCardQueryMetadata({
      databases: [testDb],
      tables: testDb.tables,
    }),
  );
  setupDatabaseEndpoints(testDb);
  setupCardDataset({ dataset: TEST_DATASET });
  setupCollectionByIdEndpoint({
    collections: [createMockCollection({ id: 1, can_write: true })],
  });

  renderWithSDKProviders(
    <SdkQuestion
      questionId={null}
      deserializedCard={createMockUnsavedCard({
        dataset_query: Lib.toJsQuery(
          withDefaultFilter ? defaultedQuery : tableQuery,
        ),
      })}
    />,
    {
      componentProviderProps: { authConfig: createMockSdkConfig() },
      storeInitialState: state,
    },
  );

  return {
    queryCalls: () => fetchMock.callHistory.calls("dataset-post").length,
  };
};

interface SavedCopySetupOpts {
  autoRunQueries?: boolean;
  isStatic?: boolean;
  withBreakout?: boolean;
  withDownloads?: boolean;
  display?: "table" | "pivot";
}

const setupSavedCopy = ({
  autoRunQueries = false,
  isStatic = false,
  withBreakout = false,
  withDownloads = false,
  display = "table",
}: SavedCopySetupOpts = {}) => {
  const { database, tableQuery } = createRequiredFilterFixture({
    default_segment_id: null,
    required_filter_default: null,
  });
  const testDb = { ...database, auto_run_queries: autoRunQueries };
  const { state } = setupSdkState({ currentUser: createMockUser() });
  const countOperator = Lib.availableAggregationOperators(tableQuery, -1).find(
    (op) => Lib.displayInfo(tableQuery, -1, op).displayName === "Count of rows",
  );
  const baseQuery =
    withBreakout && countOperator
      ? Lib.breakout(
          Lib.aggregate(tableQuery, -1, Lib.aggregationClause(countOperator)),
          -1,
          Lib.breakoutableColumns(tableQuery, -1)[0],
        )
      : tableQuery;
  const card = createMockCard({
    id: 42,
    display,
    created_at: AFTER_RULE,
    dataset_query: Lib.toJsQuery(baseQuery),
    result_metadata: [
      createMockColumn({ name: "CATEGORY", display_name: "Category" }),
      createMockColumn({
        name: "COUNT",
        display_name: "Count",
        base_type: "type/Integer",
      }),
    ],
  });
  const dataset = createMockDataset({
    data: createMockDatasetData({
      cols: [
        createMockColumn({ name: "CATEGORY", display_name: "Category" }),
        createMockColumn({
          name: "COUNT",
          display_name: "Count",
          base_type: "type/Integer",
        }),
      ],
      rows: [["Gizmo", 10]],
    }),
  });

  setupCardEndpoints(card);
  setupCardQueryMetadataEndpoint(
    card,
    createMockCardQueryMetadata({
      databases: [testDb],
      tables: testDb.tables,
    }),
  );
  setupCardQueryEndpoints(card, dataset);
  setupCardPivotQueryEndpoint(card, dataset);
  setupCardQueryDownloadEndpoint(card, "csv");
  setupAdhocQueryDownloadEndpoint("csv", 400);
  setupLastDownloadFormatEndpoints();
  setupDatabaseEndpoints(testDb);
  setupCardDataset({ dataset });
  setupAdhocPivotQueryEndpoint(dataset);
  setupCollectionByIdEndpoint({
    collections: [createMockCollection({ id: 1, can_write: true })],
  });

  renderWithSDKProviders(
    isStatic ? (
      <StaticQuestion
        questionId={card.id}
        withChartTypeSelector
        withDownloads={withDownloads}
      />
    ) : (
      <SdkQuestion
        questionId={card.id}
        withChartTypeSelector
        withDownloads={withDownloads}
      />
    ),
    {
      componentProviderProps: { authConfig: createMockSdkConfig() },
      storeInitialState: state,
    },
  );

  return {
    cardId: card.id,
    cardQueryCalls: () =>
      fetchMock.callHistory.calls(`path:/api/card/${card.id}/query`).length,
    adhocQueryCalls: () => fetchMock.callHistory.calls("dataset-post").length,
    adhocPivotCalls: () =>
      fetchMock.callHistory.calls("dataset-pivot-post").length,
  };
};

const addRequiredFilterFromToolbar = async () => {
  await userEvent.click(await screen.findByTestId("filter-dropdown-button"));
  const picker = await screen.findByRole("dialog");
  await userEvent.click(await within(picker).findByText("Created At"));
  await userEvent.click(await screen.findByText("Today"));
};

describe("SdkQuestion required filter", () => {
  beforeAll(() => {
    mockGetBoundingClientRect();
  });

  it.each([true, false])(
    "should run the query once the required filter is added (auto_run_queries: %s)",
    async (autoRunQueries) => {
      const { queryCalls } = setup({
        autoRunQueries,
        tableOpts: { required_filter_default: null },
      });
      expect(await screen.findByText(BLOCKED_MESSAGE)).toBeInTheDocument();
      expect(queryCalls()).toBe(0);

      await addRequiredFilterFromToolbar();

      expect(await screen.findByText("Test Row")).toBeInTheDocument();
      expect(screen.queryByTestId("loading-indicator")).not.toBeInTheDocument();
      expect(screen.getByTestId("filter-dropdown-button")).toBeInTheDocument();
      expect(queryCalls()).toBe(1);
    },
  );

  it("should not rerun on a later filter change when automatic reruns are off", async () => {
    const { queryCalls } = setup({
      autoRunQueries: false,
      withDefaultFilter: true,
    });
    expect(await screen.findByText("Test Row")).toBeInTheDocument();
    expect(queryCalls()).toBe(1);

    await userEvent.click(screen.getByTestId("filter-dropdown-button"));
    await userEvent.click(await screen.findByText("Add another filter"));
    await userEvent.click(await screen.findByText("Total"));
    await userEvent.type(await screen.findByPlaceholderText("Min"), "7");
    await userEvent.type(screen.getByPlaceholderText("Max"), "9");
    await userEvent.click(screen.getByRole("button", { name: "Add filter" }));

    expect(await screen.findByText("2 filters")).toBeInTheDocument();
    await fetchMock.callHistory.flush();
    expect(queryCalls()).toBe(1);
    expect(screen.getByTestId("refresh-button")).toBeInTheDocument();
  });

  it("keeps results visible and refreshes via the card endpoint when changing chart type on a saved copy", async () => {
    const { cardQueryCalls, adhocQueryCalls } = setupSavedCopy({
      autoRunQueries: false,
    });
    expect(await screen.findByText("Gizmo")).toBeInTheDocument();
    expect(cardQueryCalls()).toBe(1);

    await userEvent.click(screen.getByTestId("chart-type-selector-button"));
    await userEvent.click(await screen.findByText("Bar"));

    expect(screen.queryByText(BLOCKED_MESSAGE)).not.toBeInTheDocument();
    expect(screen.getByTestId("visualization-root")).toBeInTheDocument();

    await userEvent.click(screen.getByTestId("refresh-button"));
    await fetchMock.callHistory.flush();

    expect(cardQueryCalls()).toBe(2);
    expect(adhocQueryCalls()).toBe(0);
    expect(screen.queryByText(BLOCKED_MESSAGE)).not.toBeInTheDocument();
  });

  it("keeps results visible when changing chart type in StaticQuestion on a saved copy", async () => {
    const { cardQueryCalls, adhocQueryCalls, adhocPivotCalls } = setupSavedCopy(
      { isStatic: true },
    );
    expect(await screen.findByText("Gizmo")).toBeInTheDocument();
    expect(cardQueryCalls()).toBe(1);

    await userEvent.click(screen.getByTestId("chart-type-selector-button"));
    await userEvent.click(await screen.findByText("Bar"));

    expect(screen.queryByText(BLOCKED_MESSAGE)).not.toBeInTheDocument();
    expect(screen.getByTestId("visualization-root")).toBeInTheDocument();
    expect(adhocQueryCalls()).toBe(0);
    expect(adhocPivotCalls()).toBe(0);
  });

  it("blocks dispatching an ad-hoc pivot query when switching an unfiltered saved copy to Pivot table", async () => {
    const { cardQueryCalls, adhocPivotCalls } = setupSavedCopy({
      withBreakout: true,
    });
    expect(await screen.findByText("Gizmo")).toBeInTheDocument();
    expect(cardQueryCalls()).toBe(1);

    await userEvent.click(screen.getByTestId("chart-type-selector-button"));
    await userEvent.click(await screen.findByText("Pivot Table"));

    expect(await screen.findByText(BLOCKED_MESSAGE)).toBeInTheDocument();
    await fetchMock.callHistory.flush();
    expect(adhocPivotCalls()).toBe(0);
  });

  it("downloads csv via the stored card endpoint after switching chart type on an unfiltered saved copy", async () => {
    const { cardId } = setupSavedCopy({
      withBreakout: true,
      withDownloads: true,
    });
    expect(await screen.findByText("Gizmo")).toBeInTheDocument();

    await userEvent.click(screen.getByTestId("chart-type-selector-button"));
    await userEvent.click(await screen.findByText("Bar"));

    await userEvent.click(
      screen.getByRole("button", { name: "Download results" }),
    );
    await userEvent.click(await screen.findByText(".csv"));
    await userEvent.click(screen.getByTestId("download-results-button"));
    await fetchMock.callHistory.flush();

    expect(
      fetchMock.callHistory.calls(`path:/api/card/${cardId}/query/csv`),
    ).toHaveLength(1);
    expect(fetchMock.callHistory.calls("path:/api/dataset/csv")).toHaveLength(
      0,
    );
  });

  it("does not fall back to the stored card when switching an unfiltered saved pivot table to Bar", async () => {
    const { cardQueryCalls, adhocQueryCalls } = setupSavedCopy({
      withBreakout: true,
      display: "pivot",
    });
    expect(await screen.findByTestId("visualization-root")).toBeInTheDocument();

    await userEvent.click(screen.getByTestId("chart-type-selector-button"));
    await userEvent.click(await screen.findByText("Bar"));

    expect(await screen.findByText(BLOCKED_MESSAGE)).toBeInTheDocument();
    await fetchMock.callHistory.flush();
    expect(cardQueryCalls()).toBe(0);
    expect(adhocQueryCalls()).toBe(0);
  });
});
