import userEvent from "@testing-library/user-event";

import { screen } from "__support__/ui";
import {
  DataPermissionValue,
  type DownloadPermission,
} from "metabase-types/api";
import { createMockDataset } from "metabase-types/api/mocks";

import { addPremiumAutoRefreshTests } from "../../shared-tests/auto-refresh.spec";
import { addPremiumSubscriptionsTests } from "../../shared-tests/subscriptions.spec";
import {
  type SetupSdkDashboardOptions,
  setupSdkDashboard,
} from "../../tests/setup";
import { InteractiveDashboard } from "../InteractiveDashboard";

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
      ...(options.enterprisePlugins ?? []),
    ],
    component: InteractiveDashboard,
  });
};

console.warn = () => {};

describe("InteractiveDashboard", () => {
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

      expect(await screen.findByTestId("no-results-image")).toBeInTheDocument();
      expect(screen.queryByLabelText("ellipsis icon")).not.toBeInTheDocument();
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
});
