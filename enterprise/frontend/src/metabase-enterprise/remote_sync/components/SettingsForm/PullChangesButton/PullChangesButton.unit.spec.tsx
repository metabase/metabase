import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupPropertiesEndpoints,
  setupRemoteSyncEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { UndoListing } from "metabase/common/components/UndoListing";
import { createMockSettings, createMockUser } from "metabase-types/api/mocks";

import { PullChangesButton } from "./PullChangesButton";

function setup() {
  const settings = createMockSettings({
    "remote-sync-enabled": true,
    "remote-sync-url": "https://github.com/acme/metabase.git",
    "remote-sync-type": "read-only",
  });

  setupPropertiesEndpoints(settings);
  setupRemoteSyncEndpoints();

  renderWithProviders(
    <>
      <PullChangesButton />
      <UndoListing />
    </>,
    {
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: true }),
        settings: mockSettings(settings),
      }),
    },
  );
}

async function getImportRequestBody(): Promise<unknown> {
  await waitFor(() =>
    expect(
      fetchMock.callHistory.calls("path:/api/ee/remote-sync/import"),
    ).toHaveLength(1),
  );
  const [call] = fetchMock.callHistory.calls("path:/api/ee/remote-sync/import");
  return call?.request?.json();
}

describe("PullChangesButton", () => {
  it("pulls changes on demand", async () => {
    setup();

    await userEvent.click(
      screen.getByRole("button", { name: "Pull changes now" }),
    );

    expect(await screen.findByText("Pulling changes")).toBeInTheDocument();
    expect(await getImportRequestBody()).toEqual({ force: true });
  });

  it("shows no success message while pull is running", async () => {
    setup();

    await userEvent.click(
      screen.getByRole("button", { name: "Pull changes now" }),
    );

    expect(await screen.findByText("Pulling changes")).toBeInTheDocument();
    expect(
      screen.queryByText("Latest changes have been pulled successfully"),
    ).not.toBeInTheDocument();
  });
});
