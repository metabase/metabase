import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupRemoteSyncChangeDiffEndpoint,
  setupRemoteSyncDirtyEndpoint,
  setupRemoteSyncDirtyEndpointError,
  setupRemoteSyncExportEndpoint,
  setupRemoteSyncExportPreflightEndpoint,
  setupRemoteSyncExportPreflightEndpointError,
} from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import type { ExportPreflightResponse } from "metabase-types/api";
import {
  createMockExportPreflightResponse,
  createMockRemoteSyncDirtyItem,
} from "metabase-types/api/mocks";

import type { SyncTask } from "../types";

import { PushModal } from "./PushModal";

const CONFLICTING_PREFLIGHT = createMockExportPreflightResponse({
  has_changes: true,
  clean: false,
  conflicts: ["Orders"],
});

const CLEAN_PREFLIGHT = createMockExportPreflightResponse({
  has_changes: true,
  clean: true,
});

type SetupOpts = {
  hasChangesError?: boolean;
  hasPreflightError?: boolean;
  preflight?: ExportPreflightResponse;
  preflightDelay?: number;
  refetchedPreflight?: ExportPreflightResponse;
};

function setup({
  hasChangesError = false,
  hasPreflightError = false,
  preflight = createMockExportPreflightResponse(),
  preflightDelay,
  refetchedPreflight,
}: SetupOpts = {}) {
  if (hasChangesError) {
    setupRemoteSyncDirtyEndpointError();
  } else {
    setupRemoteSyncDirtyEndpoint([
      createMockRemoteSyncDirtyItem({ model: "card", name: "Revenue" }),
    ]);
    setupRemoteSyncChangeDiffEndpoint();
  }
  if (hasPreflightError) {
    setupRemoteSyncExportPreflightEndpointError();
  } else if (refetchedPreflight !== undefined) {
    setupRemoteSyncExportPreflightEndpoint(preflight, { repeat: 1 });
    setupRemoteSyncExportPreflightEndpoint(refetchedPreflight);
  } else {
    setupRemoteSyncExportPreflightEndpoint(preflight, {
      delay: preflightDelay,
    });
  }
  setupRemoteSyncExportEndpoint();

  const onTaskStarted = jest.fn<void, [SyncTask]>();
  const onClose = jest.fn<void, []>();
  const getModal = (opened: boolean) => (
    <PushModal
      opened={opened}
      onTaskStarted={onTaskStarted}
      onClose={onClose}
    />
  );
  const { rerender } = renderWithProviders(getModal(true));

  const reopen = async () => {
    rerender(getModal(false));
    await waitFor(() =>
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
    );
    rerender(getModal(true));
  };

  return { onTaskStarted, reopen };
}

function getMergeRadio() {
  return screen.getByRole("radio", {
    name: "Merge the branch changes and push",
  });
}

function getOverwriteRadio() {
  return screen.getByRole("radio", {
    name: "Overwrite the branch with your content",
  });
}

async function getExportRequestBody(): Promise<unknown> {
  const [call] = fetchMock.callHistory.calls("path:/api/ee/remote-sync/export");
  return call?.request?.json();
}

describe("PushModal", () => {
  it("shows loader until changes to push are checked", async () => {
    setup({ preflightDelay: 1000 });

    expect(await screen.findByText("Loading...")).toBeInTheDocument();
    expect(screen.queryByLabelText("Commit message")).not.toBeInTheDocument();

    expect(await screen.findByLabelText("Commit message")).toBeInTheDocument();
    // The first change is selected, so its name shows in the list and in the details.
    expect(screen.getAllByText("Revenue")).toHaveLength(2);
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

  it("selects push strategy of fresh preflight over cached one when reopened", async () => {
    const { onTaskStarted, reopen } = setup({
      preflight: CONFLICTING_PREFLIGHT,
      refetchedPreflight: CLEAN_PREFLIGHT,
    });
    expect(await screen.findByLabelText("Commit message")).toBeInTheDocument();
    expect(getMergeRadio()).toBeDisabled();
    expect(getOverwriteRadio()).toBeChecked();

    await reopen();

    expect(
      await screen.findByText(
        "Your changes and the branch changes don't overlap.",
      ),
    ).toBeInTheDocument();
    expect(getMergeRadio()).toBeChecked();
    expect(getOverwriteRadio()).not.toBeChecked();

    await userEvent.click(screen.getByRole("button", { name: "Push" }));
    await waitFor(() => expect(onTaskStarted).toHaveBeenCalledTimes(1));
    expect(await getExportRequestBody()).toEqual({
      message: "Exported from Metabase",
      merge: true,
      force: false,
    });
  });
});
