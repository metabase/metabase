import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupRemoteSyncSettingsEndpoint,
  setupRemoteSyncSettingsEndpointError,
} from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import type * as Analytics from "metabase/analytics";
import { defer } from "metabase/utils/promise";
import type { UpdateRemoteSyncSettingsResponse } from "metabase-types/api";
import { createMockUpdateRemoteSyncSettingsResponse } from "metabase-types/api/mocks";

import { TurnOffModal } from "./TurnOffModal";

const { trackSimpleEvent } =
  jest.requireMock<typeof Analytics>("metabase/analytics");

type SetupOpts = {
  errorMessage?: string;
  response?: Promise<UpdateRemoteSyncSettingsResponse>;
};

function setup({ errorMessage, response }: SetupOpts = {}) {
  const onTurnOff = jest.fn<void, []>();
  const onClose = jest.fn<void, []>();
  if (errorMessage != null) {
    setupRemoteSyncSettingsEndpointError(errorMessage);
  } else {
    setupRemoteSyncSettingsEndpoint(response);
  }
  renderWithProviders(<TurnOffModal onTurnOff={onTurnOff} onClose={onClose} />);
  return { onTurnOff, onClose };
}

describe("TurnOffModal", () => {
  beforeEach(() => {
    jest.mocked(trackSimpleEvent).mockClear();
  });

  it("turns git integration off", async () => {
    const { onTurnOff } = setup();

    await userEvent.click(screen.getByRole("button", { name: "Turn off" }));

    await waitFor(() => expect(onTurnOff).toHaveBeenCalled());
    const [call] = fetchMock.callHistory.calls(
      "path:/api/ee/remote-sync/settings",
    );
    const body: unknown = await call?.request?.json();
    expect(body).toEqual({ "git-sync-url": null });
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "remote_sync_deactivated",
      triggered_from: "admin-settings",
    });
  });

  it("shows the server's message when git integration can't be turned off", async () => {
    const { onTurnOff } = setup({
      errorMessage:
        "Delete the worktrees first, then turn the git integration off.",
    });

    await userEvent.click(screen.getByRole("button", { name: "Turn off" }));

    expect(await screen.findByRole("alert")).toHaveTextContent(
      "Delete the worktrees first, then turn the git integration off.",
    );
    expect(onTurnOff).not.toHaveBeenCalled();
    expect(trackSimpleEvent).not.toHaveBeenCalled();
  });

  it("can't be submitted again while git integration is being turned off", async () => {
    const { promise, resolve } = defer<UpdateRemoteSyncSettingsResponse>();
    const { onTurnOff } = setup({ response: promise });
    const submitButton = screen.getByRole("button", { name: "Turn off" });

    await userEvent.click(submitButton);

    await waitFor(() => expect(submitButton).toBeDisabled());
    expect(onTurnOff).not.toHaveBeenCalled();

    resolve(createMockUpdateRemoteSyncSettingsResponse());

    await waitFor(() => expect(onTurnOff).toHaveBeenCalled());
  });

  it("changes nothing when it is canceled", async () => {
    const { onTurnOff, onClose } = setup();

    await userEvent.click(screen.getByRole("button", { name: "Cancel" }));

    expect(onClose).toHaveBeenCalled();
    expect(onTurnOff).not.toHaveBeenCalled();
    expect(
      fetchMock.callHistory.called("path:/api/ee/remote-sync/settings"),
    ).toBe(false);
  });
});
