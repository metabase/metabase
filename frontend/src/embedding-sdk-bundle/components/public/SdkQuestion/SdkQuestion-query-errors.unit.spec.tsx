import userEvent from "@testing-library/user-event";

import {
  setupAlertsEndpoints,
  setupCardEndpoints,
  setupCardQueriesEndpoint,
  setupCardQueryMetadataEndpoint,
  setupCollectionByIdEndpoint,
  setupDatabaseEndpoints,
  setupTableEndpoints,
} from "__support__/server-mocks";
import {
  mockGetBoundingClientRect,
  screen,
  waitForLoaderToBeRemoved,
} from "__support__/ui";
import { useSdkQuestionContext } from "embedding-sdk-bundle/components/private/SdkQuestion/context";
import { SdkQuestionDefaultView } from "embedding-sdk-bundle/components/private/SdkQuestionDefaultView";
import { renderWithSDKProviders } from "embedding-sdk-bundle/test/__support__/ui";
import { createMockSdkConfig } from "embedding-sdk-bundle/test/mocks/config";
import { setupSdkState } from "embedding-sdk-bundle/test/server-mocks/sdk-init";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import {
  createMockCard,
  createMockCardQueryMetadata,
  createMockCollection,
  createMockColumn,
  createMockDatabase,
  createMockDataset,
  createMockDatasetData,
  createMockParameter,
  createMockTable,
  createMockUser,
} from "metabase-types/api/mocks";

import { SdkQuestion } from "./SdkQuestion";

const QUERY_ERROR_STATUS = 500;
const QUERY_ERROR_TITLE = "We're experiencing server issues";

// The parameter change only runs the query when the database auto-runs.
const TEST_DB = createMockDatabase({ id: 1, auto_run_queries: true });
const TEST_TABLE = createMockTable({ id: 1, db_id: TEST_DB.id });

const TEST_PARAM = createMockParameter({
  type: "number/=",
  slug: "product_id",
  target: ["variable", ["template-tag", "product_id"]],
});

const TEST_DATASET = createMockDataset({
  data: createMockDatasetData({
    cols: [createMockColumn({ display_name: "Test Column" })],
    rows: [["Test Row"]],
  }),
});

const TEST_CARD = createMockCard({
  name: "My Question",
  parameters: [TEST_PARAM],
  dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
});

function QuestionWithTriggers() {
  const { updateParameterValues, navigateToNewCard } = useSdkQuestionContext();

  return (
    <div>
      <button onClick={() => updateParameterValues({ product_id: 1024 })}>
        Change Parameter
      </button>
      <button
        onClick={() =>
          navigateToNewCard?.({
            // A new reference, so the drill does not bail out as a no-op.
            nextCard: { ...TEST_CARD },
            previousCard: TEST_CARD,
          })
        }
      >
        Trigger Drill
      </button>
      <SdkQuestionDefaultView />
    </div>
  );
}

const setup = async () => {
  const { state } = setupSdkState({ currentUser: createMockUser() });
  let shouldQueriesFail = false;

  setupCardEndpoints(TEST_CARD);
  setupCardQueryMetadataEndpoint(
    TEST_CARD,
    createMockCardQueryMetadata({ databases: [TEST_DB], tables: [TEST_TABLE] }),
  );
  setupAlertsEndpoints(TEST_CARD, []);
  setupDatabaseEndpoints(TEST_DB);
  setupTableEndpoints(TEST_TABLE);
  setupCollectionByIdEndpoint({
    collections: [createMockCollection({ id: 1 })],
  });
  setupCardQueriesEndpoint(() =>
    shouldQueriesFail ? QUERY_ERROR_STATUS : TEST_DATASET,
  );

  renderWithSDKProviders(
    <SdkQuestion questionId={TEST_CARD.id}>
      <QuestionWithTriggers />
    </SdkQuestion>,
    {
      componentProviderProps: { authConfig: createMockSdkConfig() },
      storeInitialState: state,
    },
  );

  await waitForLoaderToBeRemoved();
  expect(await screen.findByText("Test Row")).toBeInTheDocument();

  return {
    failNextQueries: () => {
      shouldQueriesFail = true;
    },
  };
};

describe("SdkQuestion query errors after the first load", () => {
  beforeAll(() => {
    mockGetBoundingClientRect();
  });

  it("shows the query error when a SQL parameter change fails", async () => {
    const { failNextQueries } = await setup();
    failNextQueries();

    await userEvent.click(screen.getByText("Change Parameter"));

    expect(await screen.findByText(QUERY_ERROR_TITLE)).toBeInTheDocument();
    expect(screen.queryByText("Test Row")).not.toBeInTheDocument();
  });

  it("shows the query error when a drill query fails", async () => {
    const { failNextQueries } = await setup();
    failNextQueries();

    await userEvent.click(screen.getByText("Trigger Drill"));

    expect(await screen.findByText(QUERY_ERROR_TITLE)).toBeInTheDocument();
    expect(screen.queryByText("Test Row")).not.toBeInTheDocument();
  });
});
