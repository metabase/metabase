import { createMockMetadata } from "__support__/metadata";
import {
  setupAlertsEndpoints,
  setupCardEndpoints,
  setupCardQueryEndpoints,
  setupCardQueryMetadataEndpoint,
  setupCollectionByIdEndpoint,
  setupDatabaseEndpoints,
  setupDatabaseListEndpoint,
  setupNotificationChannelsEndpoints,
  setupSearchEndpoints,
  setupTableEndpoints,
} from "__support__/server-mocks";
import { screen, waitForLoaderToBeRemoved } from "__support__/ui";
import {
  TEST_DATASET,
  TEST_DB,
  TEST_TABLE,
} from "embedding-sdk-bundle/components/public/question/shared-tests/constants.spec";
import { renderWithSDKProviders } from "embedding-sdk-bundle/test/__support__/ui";
import { createMockSdkConfig } from "embedding-sdk-bundle/test/mocks/config";
import { setupSdkState } from "embedding-sdk-bundle/test/server-mocks/sdk-init";
import * as Lib from "metabase-lib";
import { createMetadataProvider } from "metabase-lib/test-helpers";
import {
  createMockCard,
  createMockCardQueryMetadata,
  createMockCollection,
  createMockParameter,
} from "metabase-types/api/mocks";

import { PreviewContent } from "./PreviewContent";

const TEST_PROVIDER = createMetadataProvider({
  databaseId: TEST_DB.id,
  metadata: createMockMetadata({ databases: [TEST_DB], tables: [TEST_TABLE] }),
});

const CARD_ID = 1;

function setup() {
  const collection = createMockCollection({ id: 1, can_write: true });
  const query = Lib.createTestNativeQuery(TEST_PROVIDER, {
    query: "select * from products where category = {{category}}",
    templateTags: { category: { type: "text" } },
  });
  const [tag] = Lib.templateTags(query);
  const card = createMockCard({
    id: CARD_ID,
    name: "SQL question",
    collection_id: collection.id,
    collection,
    dataset_query: Lib.toJsQuery(query),
    parameters: [
      createMockParameter({
        id: tag.id,
        name: "Category",
        slug: "category",
        type: "string/=",
        target: ["variable", ["template-tag", "category"]],
      }),
    ],
  });

  setupCardEndpoints(card);
  setupCardQueryMetadataEndpoint(
    card,
    createMockCardQueryMetadata({ databases: [TEST_DB], tables: [TEST_TABLE] }),
  );
  setupCardQueryEndpoints(card, TEST_DATASET);
  setupAlertsEndpoints(card, []);
  setupDatabaseEndpoints(TEST_DB);
  setupTableEndpoints(TEST_TABLE);
  setupCollectionByIdEndpoint({ collections: [collection] });
  setupNotificationChannelsEndpoints({ email: { configured: false } });
  setupSearchEndpoints([]);
  setupDatabaseListEndpoint([]);

  const { state } = setupSdkState();
  renderWithSDKProviders(<PreviewContent item={`question/${CARD_ID}`} />, {
    componentProviderProps: { authConfig: createMockSdkConfig() },
    storeInitialState: state,
  });
}

describe("PreviewContent", () => {
  it("should show the filter widgets of a SQL question", async () => {
    setup();
    await waitForLoaderToBeRemoved();

    expect(await screen.findByTestId("parameter-widget")).toBeInTheDocument();
  });

  // Guard: the default layout's controls stay while the widgets are added.
  it("should keep the default layout's downloads button", async () => {
    setup();
    await waitForLoaderToBeRemoved();

    expect(
      await screen.findByLabelText("Download results"),
    ).toBeInTheDocument();
  });

  it("should keep the chart type selector", async () => {
    setup();
    await waitForLoaderToBeRemoved();

    expect(
      await screen.findByTestId("chart-type-selector-button"),
    ).toBeInTheDocument();
  });
});
