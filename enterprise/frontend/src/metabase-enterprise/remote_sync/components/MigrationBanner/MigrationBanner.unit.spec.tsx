import userEvent from "@testing-library/user-event";

import {
  findRequests,
  setupUpdateSettingEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import type { EnterpriseSettings } from "metabase-types/api";
import { createMockUser } from "metabase-types/api/mocks";

import { MigrationBanner } from "./MigrationBanner";

function setup(settings: Partial<EnterpriseSettings>) {
  setupUpdateSettingEndpoint();
  renderWithProviders(<MigrationBanner />, {
    withRouter: true,
    storeInitialState: createMockState({
      currentUser: createMockUser({ is_superuser: true }),
      settings: mockSettings({
        "git-sync-enabled": true,
        "git-sync-branch": "main",
        "git-sync-type": "read-write",
        ...settings,
      }),
    }),
  });
}

describe("MigrationBanner", () => {
  it("says what changed and asks to push", () => {
    setup({
      "git-sync-original-type": "read-only",
      "git-sync-original-auto-import": true,
    });

    expect(screen.getByTestId("app-banner")).toHaveTextContent(
      "Git integration is now read-write, without automatic pulls, because some content isn't in your repository. Push your changes to add it, then turn read-only and automatic pulls back on.",
    );
    expect(
      screen.getByRole("link", { name: "Git integration" }),
    ).toHaveAttribute("href", "/admin/settings/git-sync");
  });

  it("says that automatic pulls stopped while instance is read-only", () => {
    setup({
      "git-sync-type": "read-only",
      "git-sync-original-type": "read-only",
      "git-sync-original-auto-import": true,
    });

    expect(screen.getByTestId("app-banner")).toHaveTextContent(
      "Git integration no longer pulls automatically because some content isn't in your repository. Push your changes to add it, then turn automatic pulls back on.",
    );
  });

  it("can be dismissed", async () => {
    setup({ "git-sync-original-type": "read-only" });
    expect(screen.getByTestId("app-banner")).toHaveTextContent(
      "Git integration is now read-write because some content isn't in your repository. Push your changes to add it, then turn read-only back on.",
    );

    await userEvent.click(screen.getByLabelText("close icon"));

    await waitFor(async () => {
      expect(await findRequests("PUT")).toMatchObject([
        { body: { value: true } },
      ]);
    });
  });

  it.each([
    {},
    { "git-sync-original-type": "read-only", "git-sync-type": "read-only" },
    {
      "git-sync-original-type": "read-only",
      "dismissed-git-sync-migration-banner": true,
    },
  ] satisfies Partial<EnterpriseSettings>[])(
    "is hidden with %j",
    (settings) => {
      setup(settings);
      expect(screen.queryByTestId("app-banner")).not.toBeInTheDocument();
    },
  );
});
