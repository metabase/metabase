import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupPropertiesEndpoints,
  setupRemoteSyncEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { createMockSettings, createMockUser } from "metabase-types/api/mocks";

import { TurnOffButton } from "./TurnOffButton";

const { trackSimpleEvent } = jest.requireMock<{
  trackSimpleEvent: jest.Mock;
}>("metabase/analytics");

function setup() {
  const settings = createMockSettings({
    "remote-sync-enabled": true,
    "remote-sync-url": "https://github.com/acme/metabase.git",
  });

  setupPropertiesEndpoints(settings);
  setupRemoteSyncEndpoints();

  renderWithProviders(<TurnOffButton />, {
    storeInitialState: createMockState({
      currentUser: createMockUser({ is_superuser: true }),
      settings: mockSettings(settings),
    }),
  });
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
    expect(await call?.request?.json()).toEqual({ "remote-sync-url": null });
    await waitFor(() =>
      expect(trackSimpleEvent).toHaveBeenCalledWith({
        event: "remote_sync_deactivated",
        triggered_from: "admin-settings",
      }),
    );
  });
});
