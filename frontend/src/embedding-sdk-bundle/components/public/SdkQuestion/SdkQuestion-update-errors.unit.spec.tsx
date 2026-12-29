import userEvent from "@testing-library/user-event";

import {
  setupAdhocQueryMetadataEndpoint,
  setupAlertsEndpoints,
  setupCardDataset,
  setupCardEndpoints,
  setupCardQueriesEndpoint,
  setupCardQueryMetadataEndpoint,
  setupCollectionByIdEndpoint,
  setupDatabaseEndpoints,
} from "__support__/server-mocks";
import { mockGetBoundingClientRect, screen } from "__support__/ui";
import { SdkQuestionDefaultView } from "embedding-sdk-bundle/components/private/SdkQuestionDefaultView";
import { renderWithSDKProviders } from "embedding-sdk-bundle/test/__support__/ui";
import { createMockSdkConfig } from "embedding-sdk-bundle/test/mocks/config";
import { setupSdkState } from "embedding-sdk-bundle/test/server-mocks/sdk-init";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type { Card } from "metabase-types/api";
import {
  createMockCard,
  createMockCardQueryMetadata,
  createMockCollection,
  createMockColumn,
  createMockDataset,
  createMockDatasetData,
  createMockParameter,
  createMockUser,
} from "metabase-types/api/mocks";
import {
  PRODUCTS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { SdkQuestion } from "./SdkQuestion";

// A changed question only runs by itself when its database auto-runs queries.
const TEST_DB = createSampleDatabase({ auto_run_queries: true });

const TEST_DATASET = createMockDataset({
  data: createMockDatasetData({
    cols: [createMockColumn({ display_name: "Test Column" })],
    rows: [["Test Row"]],
  }),
});

const SQL_QUERY = Lib.createTestNativeQuery(SAMPLE_PROVIDER, {
  query: "select category from products where category = {{category}}",
  templateTags: { category: { type: "text" } },
});

const SQL_CARD = createMockCard({
  dataset_query: Lib.toJsQuery(SQL_QUERY),
  parameters: Lib.templateTags(SQL_QUERY).map((tag) =>
    createMockParameter({
      id: tag.id,
      name: "Category",
      slug: tag.name,
      type: "string/=",
      target: ["variable", ["template-tag", tag.name]],
    }),
  ),
});

const FILTERED_CARD = createMockCard({
  dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, {
    stages: [
      {
        source: { type: "table", id: PRODUCTS_ID },
        filters: [
          {
            type: "operator",
            operator: "=",
            args: [
              { type: "column", name: "CATEGORY" },
              { type: "literal", value: "Gadget" },
            ],
          },
        ],
      },
    ],
  }),
});

interface SetupOpts {
  card: Card;
}

const setup = async ({ card }: SetupOpts) => {
  const { state } = setupSdkState({ currentUser: createMockUser() });
  const metadata = createMockCardQueryMetadata({ databases: [TEST_DB] });
  let isFirstRun = true;

  setupCardEndpoints(card);
  setupCardQueryMetadataEndpoint(card, metadata);
  setupAdhocQueryMetadataEndpoint(metadata);
  setupAlertsEndpoints(card, []);
  setupDatabaseEndpoints(TEST_DB);
  setupCollectionByIdEndpoint({
    collections: [createMockCollection({ id: 1 })],
  });
  // The saved question's query succeeds once, then every query fails.
  setupCardQueriesEndpoint(() => {
    if (isFirstRun) {
      isFirstRun = false;
      return TEST_DATASET;
    }
    return 500;
  });
  setupCardDataset({ status: 500 });

  renderWithSDKProviders(
    <SdkQuestion questionId={card.id}>
      <SdkQuestion.SqlParametersList />
      <SdkQuestionDefaultView />
    </SdkQuestion>,
    {
      componentProviderProps: { authConfig: createMockSdkConfig() },
      storeInitialState: state,
    },
  );

  expect(await screen.findByText("Test Row")).toBeInTheDocument();
};

const expectQueryErrorInsteadOfOldRows = async () => {
  expect(
    await screen.findByText("We're experiencing server issues"),
  ).toBeInTheDocument();
  expect(screen.queryByText("Test Row")).not.toBeInTheDocument();
};

describe("SdkQuestion with a query that fails after the question changes", () => {
  beforeAll(() => {
    mockGetBoundingClientRect();
  });

  it("shows the query error when a SQL parameter changes", async () => {
    await setup({ card: SQL_CARD });

    await userEvent.type(
      screen.getByPlaceholderText("Category"),
      "Widget{enter}",
    );

    await expectQueryErrorInsteadOfOldRows();
  });

  it("shows the query error when a filter is removed", async () => {
    await setup({ card: FILTERED_CARD });

    await userEvent.click(screen.getByText("1 filter"));
    await userEvent.click(await screen.findByLabelText("close icon"));

    await expectQueryErrorInsteadOfOldRows();
  });
});
