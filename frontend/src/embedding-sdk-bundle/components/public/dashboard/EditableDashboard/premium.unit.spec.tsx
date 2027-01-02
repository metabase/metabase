import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCollectionItemsEndpoint,
  setupEmbeddingDataPickerDecisionEndpoints,
  setupSearchEndpoints,
} from "__support__/server-mocks";
import { screen, within } from "__support__/ui";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import {
  DataPermissionValue,
  type DownloadPermission,
} from "metabase-types/api";
import {
  createMockCollection,
  createMockDataset,
} from "metabase-types/api/mocks";

import { addPremiumAutoRefreshTests } from "../shared-tests/auto-refresh.spec";
import { addPremiumSubscriptionsTests } from "../shared-tests/subscriptions.spec";
import {
  type SetupSdkDashboardOptions,
  setupSdkDashboard,
} from "../tests/setup";

import { EditableDashboard } from "./EditableDashboard";

const setupPremium = async (
  options: Omit<SetupSdkDashboardOptions, "component"> = {},
) => {
  return setupSdkDashboard({
    ...options,
    tokenFeatures: {
      embedding_sdk: true,
      ...options.tokenFeatures,
    },
    enterprisePlugins: [
      "sdk_notifications",
      "embedding",
      ...(options.enterprisePlugins ?? []),
    ],
    component: EditableDashboard,
  });
};

describe("EditableDashboard", () => {
  addPremiumSubscriptionsTests(setupPremium);
  addPremiumAutoRefreshTests(setupPremium);

  describe("download permissions", () => {
    const setupDownloadPermissions = (download_perms?: DownloadPermission) =>
      setupPremium({
        props: { withDownloads: true },
        tokenFeatures: { advanced_permissions: true },
        enterprisePlugins: ["embedding-sdk"],
        tableCardQueryResponse: createMockDataset({ data: { download_perms } }),
      });

    it("should not show the download option in the dashcard when the user cannot download results", async () => {
      await setupDownloadPermissions(DataPermissionValue.NONE);

      await userEvent.click(await screen.findByLabelText("ellipsis icon"));

      expect(await screen.findByLabelText("Edit question")).toBeInTheDocument();
      expect(
        screen.queryByLabelText("Download results"),
      ).not.toBeInTheDocument();
    });

    it.each<{ downloadPerms?: DownloadPermission }>([
      { downloadPerms: DataPermissionValue.FULL },
      { downloadPerms: DataPermissionValue.LIMITED },
      { downloadPerms: undefined },
    ])(
      "should show the download option in the dashcard when the download permission is $downloadPerms",
      async ({ downloadPerms }) => {
        await setupDownloadPermissions(downloadPerms);

        await userEvent.click(await screen.findByLabelText("ellipsis icon"));

        expect(
          await screen.findByLabelText("Download results"),
        ).toBeInTheDocument();
      },
    );
  });

  it("should allow to create a new question in addition to adding existing questions", async () => {
    await setupPremium();
    setupSimpleDataPickerEndpoints();

    expect(screen.getByTestId("dashboard-header")).toBeInTheDocument();

    await userEvent.click(
      within(screen.getByTestId("dashboard-header")).getByLabelText(
        "Edit dashboard",
      ),
    );
    await userEvent.click(
      screen.getByRole("button", { name: "Add questions" }),
    );
    await userEvent.click(screen.getByRole("button", { name: "New Question" }));

    // We should render the simple data picker at this point
    expect(screen.queryByTestId("dashboard-header")).not.toBeInTheDocument();
    expect(
      await screen.findByRole("button", { name: "Pick your starting data" }),
    ).toBeInTheDocument();

    // Default `entityTypes` should be `["model", "table"]`
    // EmbeddingDataPicker makes a call to `/api/search` with limit=0 to decide if SimpleDataPicker should be used
    // then SimpleDataPicker makes a call to `/api/search` to fetch the data
    const dataPickerDataCalls = fetchMock.callHistory.calls("path:/api/search");
    expect(dataPickerDataCalls).toHaveLength(2);
    const dataPickerDataCallUrl = dataPickerDataCalls[1].url;
    expect(dataPickerDataCallUrl).toContain("models=dataset");
    expect(dataPickerDataCallUrl).toContain("models=table");
  });
});

function setupSimpleDataPickerEndpoints() {
  // These endpoints are used in the simple data picker
  setupCollectionItemsEndpoint({
    collection: createMockCollection(ROOT_COLLECTION),
    collectionItems: [],
  });
  setupEmbeddingDataPickerDecisionEndpoints("flat");
  setupSearchEndpoints([]);
}
