import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupRemoteSyncCurrentTaskEndpoint,
  setupRemoteSyncImportEndpoint,
} from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor } from "__support__/ui";

import { PullChangesButton } from "./PullChangesButton";

function setup() {
  setupRemoteSyncCurrentTaskEndpoint();
  setupRemoteSyncImportEndpoint();
  renderWithProviders(<PullChangesButton />);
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
});
