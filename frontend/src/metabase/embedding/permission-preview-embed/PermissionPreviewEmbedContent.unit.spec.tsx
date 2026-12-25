import userEvent from "@testing-library/user-event";

import { createMockMetadata } from "__support__/metadata";
import {
  setupAlertsEndpoints,
  setupCardEndpoints,
  setupCardQueryEndpoints,
  setupCardQueryMetadataEndpoint,
  setupCollectionByIdEndpoint,
  setupCollectionItemsEndpoint,
  setupCollectionsEndpoints,
  setupDatabaseEndpoints,
  setupDatabaseListEndpoint,
  setupNotificationChannelsEndpoints,
  setupSearchEndpoints,
  setupTableEndpoints,
} from "__support__/server-mocks";
import {
  mockGetBoundingClientRect,
  screen,
  waitForLoaderToBeRemoved,
} from "__support__/ui";
import {
  TEST_DATASET,
  TEST_DB,
  TEST_TABLE,
} from "embedding-sdk-bundle/components/public/question/shared-tests/constants.spec";
import { renderWithSDKProviders } from "embedding-sdk-bundle/test/__support__/ui";
import { createMockSdkConfig } from "embedding-sdk-bundle/test/mocks/config";
import { setupSdkState } from "embedding-sdk-bundle/test/server-mocks/sdk-init";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import * as Lib from "metabase-lib";
import { createMetadataProvider } from "metabase-lib/test-helpers";
import {
  createMockCard,
  createMockCardQueryMetadata,
  createMockCollection,
  createMockCollectionItem,
  createMockParameter,
} from "metabase-types/api/mocks";

import { PermissionPreviewEmbedContent } from "./PermissionPreviewEmbedContent";

const TEST_PROVIDER = createMetadataProvider({
  databaseId: TEST_DB.id,
  metadata: createMockMetadata({ databases: [TEST_DB], tables: [TEST_TABLE] }),
});

const CARD_ID = 1;

interface SetupOpts {
  initialItem?: string;
  missingItem?: string | null;
}

function setup({
  initialItem = `question/${CARD_ID}`,
  missingItem = null,
}: SetupOpts = {}) {
  const onNavigate = jest.fn<void, [string]>();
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
  const rootCollection = createMockCollection({ ...ROOT_COLLECTION });
  setupCollectionsEndpoints({ collections: [collection], rootCollection });
  setupCollectionItemsEndpoint({
    collection: rootCollection,
    collectionItems: [
      createMockCollectionItem({
        id: CARD_ID,
        model: "card",
        name: "SQL question",
      }),
    ],
  });
  setupNotificationChannelsEndpoints({ email: { configured: false } });
  setupSearchEndpoints([]);
  setupDatabaseListEndpoint([]);

  const { state } = setupSdkState();
  renderWithSDKProviders(
    <PermissionPreviewEmbedContent
      initialItem={initialItem}
      missingItem={missingItem}
      onNavigate={onNavigate}
    />,
    {
      componentProviderProps: { authConfig: createMockSdkConfig() },
      storeInitialState: state,
    },
  );

  return { onNavigate };
}

describe("PermissionPreviewEmbedContent", () => {
  beforeAll(() => {
    mockGetBoundingClientRect();
  });

  it("should report what is open, from the collection browser into an item and back", async () => {
    const { onNavigate } = setup({ initialItem: "collection/root" });

    await userEvent.click(await screen.findByText("SQL question"));
    expect(onNavigate).toHaveBeenLastCalledWith(`question/${CARD_ID}`);

    await userEvent.click(
      screen.getByRole("button", { name: /Back to collections$/ }),
    );
    expect(onNavigate).toHaveBeenLastCalledWith("collection/root");
  });

  it("should show the not found page for an item that names nothing", async () => {
    setup({ initialItem: "not-found" });

    expect(await screen.findByText("We're a little lost...")).toBeVisible();
  });

  it.each([`question/${CARD_ID}`, "collection/1"])(
    "should show the not found page for %s when it doesn't exist",
    async (item) => {
      setup({ initialItem: item, missingItem: item });

      expect(await screen.findByText("We're a little lost...")).toBeVisible();
    },
  );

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
