import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupRemoteSyncSettingsEndpoint } from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";

import { TurnOffButton } from "./TurnOffButton";

const { trackSimpleEvent } = jest.requireMock<{
  trackSimpleEvent: jest.Mock;
}>("metabase/analytics");

type SetupOpts = {
  hasNonDefaultWorktrees?: boolean;
};

function setup({ hasNonDefaultWorktrees = false }: SetupOpts = {}) {
  setupRemoteSyncSettingsEndpoint();
  renderWithProviders(
    <TurnOffButton hasNonDefaultWorktrees={hasNonDefaultWorktrees} />,
  );
}

describe("TurnOffButton", () => {
  it("turns git integration off after confirmation", async () => {
    setup();

    await userEvent.click(
      screen.getByRole("button", { name: "Turn off git integration" }),
    );
    expect(
      fetchMock.callHistory.calls("path:/api/ee/remote-sync/settings"),
    ).toHaveLength(0);
    await userEvent.click(
      within(await screen.findByRole("dialog")).getByRole("button", {
        name: "Turn off",
      }),
    );

    await waitFor(() =>
      expect(
        fetchMock.callHistory.calls("path:/api/ee/remote-sync/settings"),
      ).toHaveLength(1),
    );
    const [call] = fetchMock.callHistory.calls(
      "path:/api/ee/remote-sync/settings",
    );
    expect(await call?.request?.json()).toEqual({ "git-sync-url": null });
    await waitFor(() =>
      expect(trackSimpleEvent).toHaveBeenCalledWith({
        event: "remote_sync_deactivated",
        triggered_from: "admin-settings",
      }),
    );
  });

  it.each([
    { hasNonDefaultWorktrees: true, isWorktreeWarningShown: true },
    { hasNonDefaultWorktrees: false, isWorktreeWarningShown: false },
  ])(
    "warns about deleting worktrees only when they exist: $hasNonDefaultWorktrees",
    async ({ hasNonDefaultWorktrees, isWorktreeWarningShown }) => {
      setup({ hasNonDefaultWorktrees });

      await userEvent.click(
        screen.getByRole("button", { name: "Turn off git integration" }),
      );

      expect(await screen.findByRole("dialog")).toBeInTheDocument();
      expect(
        screen.queryByText(
          /Worktrees are deleted with their changes and their replacement tables/,
        ) != null,
      ).toBe(isWorktreeWarningShown);
    },
  );
});
