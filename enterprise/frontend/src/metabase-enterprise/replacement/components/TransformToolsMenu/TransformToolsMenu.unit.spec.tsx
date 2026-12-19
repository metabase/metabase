import userEvent from "@testing-library/user-event";

import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { transformMigrateModels } from "metabase/urls";
import type { EnterpriseSettings } from "metabase-types/api";
import { createMockUser } from "metabase-types/api/mocks";

import { TransformToolsMenu } from "./TransformToolsMenu";

type SetupOpts = {
  remoteSyncType?: EnterpriseSettings["git-sync-type"];
};

function setup({ remoteSyncType }: SetupOpts) {
  renderWithProviders(<TransformToolsMenu />, {
    storeInitialState: createMockState({
      settings: mockSettings({
        "git-sync-type": remoteSyncType,
        "git-sync-enabled": remoteSyncType != null,
      }),
      currentUser: createMockUser({ is_superuser: true }),
    }),
  });
}

describe("TransformToolsMenu", () => {
  it("offers the models migration", async () => {
    setup({});

    await userEvent.click(screen.getByRole("button", { name: /Tools/ }));

    expect(
      screen.getByRole("menuitem", { name: /Migrate models/ }),
    ).toHaveAttribute("href", transformMigrateModels());
  });

  it("shows the models migration disabled in remote sync read-only mode", async () => {
    setup({ remoteSyncType: "read-only" });

    await userEvent.click(screen.getByRole("button", { name: /Tools/ }));

    expect(
      screen.getByRole("menuitem", { name: /Migrate models/ }),
    ).toBeDisabled();
  });
});
