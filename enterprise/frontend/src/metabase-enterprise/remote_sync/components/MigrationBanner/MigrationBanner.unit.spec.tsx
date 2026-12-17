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
  it("asks to turn off protection while main branch is protected", () => {
    setup({
      "git-sync-original-type": "read-only",
      "git-sync-original-auto-import": true,
      "git-sync-branch-read-only": true,
    });

    expect(screen.getByTestId("app-banner")).toHaveTextContent(
      "Library and transforms now always sync, but some content isn't in your repository, so Git integration switched to read-write. Turn off main branch protection in Admin settings to push it.",
    );
    expect(
      screen.getByRole("link", { name: "Admin settings" }),
    ).toHaveAttribute("href", "/admin/settings/git-sync");
  });

  it.each([
    {
      settings: {
        "git-sync-original-type": "read-only",
        "git-sync-original-auto-import": true,
      },
      message:
        "switched to read-write. Push it, then go back to read-only with automatic pulls in Admin settings.",
    },
    {
      settings: {
        "git-sync-type": "read-only",
        "git-sync-original-auto-import": true,
      },
      message:
        "stopped pulling automatically. Push it, then turn automatic pulls back on in Admin settings.",
    },
  ] satisfies { settings: Partial<EnterpriseSettings>; message: string }[])(
    "shows '$message'",
    ({ settings, message }) => {
      setup(settings);
      expect(screen.getByTestId("app-banner")).toHaveTextContent(message);
    },
  );

  it("can be dismissed", async () => {
    setup({ "git-sync-original-type": "read-only" });
    expect(screen.getByTestId("app-banner")).toHaveTextContent(
      "switched to read-write. Push it, then go back to read-only in Admin settings.",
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
