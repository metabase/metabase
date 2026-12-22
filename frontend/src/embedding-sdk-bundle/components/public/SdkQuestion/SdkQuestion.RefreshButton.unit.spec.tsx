import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupAdhocQueryMetadataEndpoint,
  setupAlertsEndpoints,
  setupCardDataset,
  setupCardEndpoints,
  setupCardQueryEndpoints,
  setupCardQueryErrorEndpoint,
  setupCardQueryMetadataEndpoint,
  setupCollectionByIdEndpoint,
  setupDatabaseEndpoints,
  setupTableEndpoints,
} from "__support__/server-mocks";
import { screen, waitFor } from "__support__/ui";
import { renderWithSDKProviders } from "embedding-sdk-bundle/test/__support__/ui";
import { createMockSdkConfig } from "embedding-sdk-bundle/test/mocks/config";
import { setupSdkState } from "embedding-sdk-bundle/test/server-mocks/sdk-init";
import type { MetabaseQuestion } from "embedding-sdk-bundle/types/question";
import { createRequiredFilterFixture } from "metabase/querying/required-filter/test-utils";
import { defer } from "metabase/utils/promise";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type { Dataset } from "metabase-types/api";
import {
  createMockCard,
  createMockCardQueryMetadata,
  createMockCollection,
  createMockColumn,
  createMockDatabase,
  createMockDataset,
  createMockDatasetData,
  createMockTable,
  createMockUnsavedCard,
  createMockUser,
} from "metabase-types/api/mocks";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import { SdkQuestion } from "./SdkQuestion";

const TEST_USER = createMockUser();
const TEST_DB_ID = 1;

const TEST_TABLE_ID = 1;
const TEST_TABLE = createMockTable({ id: TEST_TABLE_ID, db_id: TEST_DB_ID });

const TEST_COLUMN = createMockColumn({
  display_name: "Test Column",
  name: "Test Column",
});

const TEST_DATASET = createMockDataset({
  data: createMockDatasetData({
    cols: [TEST_COLUMN],
    rows: [["Test Row"]],
  }),
});

const setup = ({
  autoRunQueries,
  cardQueryError,
  getCardQueryResponse = () => TEST_DATASET,
}: {
  autoRunQueries: boolean;
  cardQueryError?: string;
  getCardQueryResponse?: () => Dataset | Promise<Dataset>;
}) => {
  const onRun = jest.fn();
  const testDb = createMockDatabase({
    id: TEST_DB_ID,
    auto_run_queries: autoRunQueries,
  });
  const { state } = setupSdkState({
    currentUser: TEST_USER,
  });

  const card = createMockCard({
    enable_embedding: true,
    dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
  });

  setupCardEndpoints(card);
  setupCardQueryMetadataEndpoint(
    card,
    createMockCardQueryMetadata({
      databases: [testDb],
      tables: [TEST_TABLE],
    }),
  );
  setupAlertsEndpoints(card, []);
  setupDatabaseEndpoints(testDb);
  setupTableEndpoints(TEST_TABLE);
  if (cardQueryError) {
    setupCardQueryErrorEndpoint(card, { error: cardQueryError });
  } else {
    setupCardQueryEndpoints(card, getCardQueryResponse);
  }
  setupCollectionByIdEndpoint({
    collections: [createMockCollection({ id: 1, can_write: true })],
  });

  const queryPath = `path:/api/card/${card.id}/query`;

  const { unmount } = renderWithSDKProviders(
    <SdkQuestion questionId={card.id} onRun={onRun}>
      <SdkQuestion.Title />
      <SdkQuestion.RefreshButton />
    </SdkQuestion>,
    {
      componentProviderProps: {
        authConfig: createMockSdkConfig(),
      },
      storeInitialState: state,
    },
  );

  const lastQueryBody = async () => {
    const [lastCall] = fetchMock.callHistory.calls(queryPath).slice(-1);
    return lastCall?.request?.clone().json();
  };

  return {
    onRun,
    unmount,
    lastQueryBody,
    queryCalls: () => fetchMock.callHistory.calls(queryPath).length,
  };
};

describe("SdkQuestion.RefreshButton", () => {
  it("should not render when automatic reruns are on", async () => {
    setup({ autoRunQueries: true });

    expect(await screen.findByText("Question")).toBeInTheDocument();
    expect(screen.queryByTestId("refresh-button")).not.toBeInTheDocument();
  });

  it("should rerun the query when automatic reruns are off", async () => {
    const { queryCalls, onRun, lastQueryBody } = setup({
      autoRunQueries: false,
    });

    const button = await screen.findByTestId("refresh-button");
    await waitFor(() => expect(queryCalls()).toBe(1));

    expect(onRun).not.toHaveBeenCalled();

    await userEvent.click(button);

    await waitFor(() => expect(queryCalls()).toBe(2));
    await waitFor(() => expect(onRun).toHaveBeenCalledTimes(1));
    expect(await lastQueryBody()).toMatchObject({ ignore_cache: true });
  });

  it("should rerun the query and call onRun with the question when the query keeps failing (EMB-2655)", async () => {
    const { queryCalls, onRun } = setup({
      autoRunQueries: false,
      cardQueryError: "Query failed",
    });

    const button = await screen.findByTestId("refresh-button");
    await waitFor(() => expect(queryCalls()).toBe(1));

    await userEvent.click(button);

    await waitFor(() => expect(queryCalls()).toBe(2));
    await waitFor(() =>
      expect(onRun).toHaveBeenCalledWith(
        expect.objectContaining({ id: expect.any(Number) }),
      ),
    );
  });

  it("should call onRun with no question when the rerun is cancelled", async () => {
    const pendingRerun = defer<Dataset>();
    let isRerun = false;
    const { queryCalls, onRun, unmount } = setup({
      autoRunQueries: false,
      getCardQueryResponse: () =>
        isRerun ? pendingRerun.promise : TEST_DATASET,
    });

    const button = await screen.findByTestId("refresh-button");
    await waitFor(() => expect(queryCalls()).toBe(1));

    isRerun = true;
    await userEvent.click(button);
    await waitFor(() => expect(queryCalls()).toBe(2));

    // Unmounting cancels the running query.
    unmount();

    await waitFor(() => expect(onRun).toHaveBeenCalledTimes(1));
    expect(onRun).toHaveBeenCalledWith(undefined);
  });

  it("should disable refresh and block running when a required filter is violated", async () => {
    const onRun = jest.fn<void, [MetabaseQuestion | undefined]>();
    const { database, tableQuery } = createRequiredFilterFixture();
    const requiredFilterDb = { ...database, auto_run_queries: false };
    const ordersTable = checkNotNull(
      requiredFilterDb.tables?.find((table) => table.id === ORDERS_ID),
    );
    const violatedCard = createMockUnsavedCard({
      dataset_query: Lib.toJsQuery(tableQuery),
    });

    const { state } = setupSdkState({ currentUser: TEST_USER });

    setupAdhocQueryMetadataEndpoint(
      createMockCardQueryMetadata({
        databases: [requiredFilterDb],
        tables: [ordersTable],
      }),
    );
    setupDatabaseEndpoints(requiredFilterDb);
    setupCardDataset({ dataset: TEST_DATASET });
    setupCollectionByIdEndpoint({
      collections: [createMockCollection({ id: 1, can_write: true })],
    });

    renderWithSDKProviders(
      <SdkQuestion
        questionId={null}
        deserializedCard={violatedCard}
        onRun={onRun}
      >
        <SdkQuestion.Title />
        <SdkQuestion.RefreshButton />
      </SdkQuestion>,
      {
        componentProviderProps: {
          authConfig: createMockSdkConfig(),
        },
        storeInitialState: state,
      },
    );

    const button = await screen.findByTestId("refresh-button");
    expect(button).toBeDisabled();

    await userEvent.click(button);
    expect(onRun).not.toHaveBeenCalled();
    expect(fetchMock.callHistory.calls("dataset-post")).toHaveLength(0);
  });
});
