import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupAdhocQueryMetadataEndpoint,
  setupCardDataset,
  setupCollectionByIdEndpoint,
  setupDatabaseEndpoints,
} from "__support__/server-mocks";
import { mockGetBoundingClientRect, screen, within } from "__support__/ui";
import { renderWithSDKProviders } from "embedding-sdk-bundle/test/__support__/ui";
import { createMockSdkConfig } from "embedding-sdk-bundle/test/mocks/config";
import { setupSdkState } from "embedding-sdk-bundle/test/server-mocks/sdk-init";
import { createRequiredFilterFixture } from "metabase/querying/required-filter/test-utils";
import * as Lib from "metabase-lib";
import type { Table } from "metabase-types/api";
import {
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
});
