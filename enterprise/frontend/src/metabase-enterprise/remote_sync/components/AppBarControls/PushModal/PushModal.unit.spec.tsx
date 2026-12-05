import {
  setupRemoteSyncDirtyEndpoint,
  setupRemoteSyncDirtyEndpointError,
  setupRemoteSyncExportPreflightEndpoint,
  setupRemoteSyncExportPreflightEndpointError,
} from "__support__/server-mocks";
import { renderWithProviders, screen } from "__support__/ui";
import {
  createMockExportPreflightResponse,
  createMockRemoteSyncDirtyItem,
} from "metabase-types/api/mocks";

import type { SyncTask } from "../types";

import { PushModal } from "./PushModal";

type SetupOpts = {
  hasChangesError?: boolean;
  hasPreflightError?: boolean;
  preflightDelay?: number;
};

function setup({
  hasChangesError = false,
  hasPreflightError = false,
  preflightDelay,
}: SetupOpts = {}) {
  if (hasChangesError) {
    setupRemoteSyncDirtyEndpointError();
  } else {
    setupRemoteSyncDirtyEndpoint([
      createMockRemoteSyncDirtyItem({ model: "card", name: "Revenue" }),
    ]);
  }
  if (hasPreflightError) {
    setupRemoteSyncExportPreflightEndpointError();
  } else {
    setupRemoteSyncExportPreflightEndpoint(
      createMockExportPreflightResponse(),
      { delay: preflightDelay },
    );
  }
  renderWithProviders(
    <PushModal
      opened
      onTaskStarted={jest.fn<void, [SyncTask]>()}
      onClose={jest.fn<void, []>()}
    />,
  );
}

describe("PushModal", () => {
  it("shows loader until changes to push are checked", async () => {
    setup({ preflightDelay: 1000 });

    expect(await screen.findByText("Loading...")).toBeInTheDocument();
    expect(screen.queryByLabelText("Commit message")).not.toBeInTheDocument();

    expect(await screen.findByLabelText("Commit message")).toBeInTheDocument();
    expect(screen.getByText("Revenue")).toBeInTheDocument();
    expect(screen.queryByText("Loading...")).not.toBeInTheDocument();
  });

  it.each([
    { hasChangesError: true, hasPreflightError: false },
    { hasChangesError: false, hasPreflightError: true },
  ])(
    "shows error instead of push form when changes can't be checked (%o)",
    async (opts) => {
      setup(opts);

      expect(await screen.findByText("An error occurred")).toBeInTheDocument();
      expect(screen.queryByLabelText("Commit message")).not.toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Push" }),
      ).not.toBeInTheDocument();
    },
  );
});
