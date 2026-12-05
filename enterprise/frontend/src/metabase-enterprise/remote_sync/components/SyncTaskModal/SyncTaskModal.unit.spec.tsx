import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupRemoteSyncCancelTaskEndpoint,
  setupRemoteSyncCurrentTaskEndpoint,
  setupRemoteSyncCurrentTaskEndpointError,
} from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import type { RemoteSyncTask } from "metabase-types/api";
import {
  createMockRemoteSyncPulledOutcome,
  createMockRemoteSyncTask,
} from "metabase-types/api/mocks";

import { SyncTaskModal } from "./SyncTaskModal";

type SetupOpts = {
  task?: RemoteSyncTask;
  taskId?: number;
  hasTaskError?: boolean;
  taskDelay?: number;
};

function setup({
  task = createMockRemoteSyncTask({ id: 1 }),
  taskId = 1,
  hasTaskError = false,
  taskDelay,
}: SetupOpts = {}) {
  const onClose = jest.fn<void, []>();
  if (hasTaskError) {
    setupRemoteSyncCurrentTaskEndpointError();
  } else {
    setupRemoteSyncCurrentTaskEndpoint(task, { delay: taskDelay });
  }
  setupRemoteSyncCancelTaskEndpoint();
  renderWithProviders(
    <SyncTaskModal title="Pulling changes" taskId={taskId} onClose={onClose} />,
  );
  return { onClose };
}

describe("SyncTaskModal", () => {
  it("shows loader until task loads", async () => {
    setup({ taskDelay: 1000 });

    expect(await screen.findByText("Loading...")).toBeInTheDocument();
    expect(screen.queryByRole("progressbar")).not.toBeInTheDocument();

    expect(await screen.findByRole("progressbar")).toBeInTheDocument();
    expect(screen.queryByText("Loading...")).not.toBeInTheDocument();
  });

  it("shows error when task can't be loaded, which can be dismissed", async () => {
    const { onClose } = setup({ hasTaskError: true });

    expect(await screen.findByText("An error occurred")).toBeInTheDocument();
    expect(screen.queryByRole("progressbar")).not.toBeInTheDocument();

    await userEvent.click(screen.getByRole("button", { name: "Done" }));

    expect(onClose).toHaveBeenCalledTimes(1);
  });

  it("shows progress of running tasks, which can be cancelled", async () => {
    const { onClose } = setup({
      task: createMockRemoteSyncTask({ id: 1, progress: 0.5 }),
    });

    expect(screen.getByText("Pulling changes")).toBeInTheDocument();
    await waitFor(() =>
      expect(screen.getByRole("progressbar")).toHaveAttribute(
        "aria-valuenow",
        "50",
      ),
    );

    await userEvent.click(screen.getByRole("button", { name: "Cancel" }));

    expect(
      fetchMock.callHistory.called(
        "path:/api/ee/remote-sync/current-task/cancel",
      ),
    ).toBe(true);
    expect(onClose).not.toHaveBeenCalled();
  });

  it("shows what running task does and who started it", async () => {
    setup({
      task: createMockRemoteSyncTask({
        id: 1,
        sync_task_type: "export",
        initiated_by_user: {
          id: 2,
          first_name: "Test",
          last_name: "User",
          email: "user@example.com",
        },
      }),
    });

    expect(await screen.findByText("Exporting content…")).toBeInTheDocument();
    expect(screen.getByText(/^Started by Test User at /)).toBeInTheDocument();
    expect(
      screen.getByText(
        "Please wait until this finishes before editing content.",
      ),
    ).toBeInTheDocument();
  });

  it("shows where cancelled task stopped", async () => {
    setup({
      task: createMockRemoteSyncTask({
        id: 1,
        status: "cancelled",
        progress: 0.5,
        error_message:
          "The sync stopped because the server didn't respond for 5 minutes. It may have restarted.",
      }),
    });

    expect(
      await screen.findByText(/^Stopped at 50% · Started at /),
    ).toBeInTheDocument();
  });

  it("closes when task succeeds", async () => {
    const { onClose } = setup({
      task: createMockRemoteSyncTask({
        id: 1,
        status: "successful",
        outcome: createMockRemoteSyncPulledOutcome({ count: 2 }),
      }),
    });

    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
  });

  it("shows why task failed", async () => {
    const { onClose } = setup({
      task: createMockRemoteSyncTask({
        id: 1,
        status: "errored",
        error_message: "Repository not found",
      }),
    });

    expect(await screen.findByText("Repository not found")).toBeInTheDocument();
    expect(onClose).not.toHaveBeenCalled();

    await userEvent.click(screen.getByRole("button", { name: "Done" }));

    expect(onClose).toHaveBeenCalledTimes(1);
  });

  it("lists what collided when conflicts stop task", async () => {
    setup({
      task: createMockRemoteSyncTask({
        id: 1,
        status: "conflict",
        conflicts: ["Orders by month"],
      }),
    });

    expect(
      await screen.findByText(
        "The same content was changed here and on the branch.",
      ),
    ).toBeInTheDocument();
    expect(screen.getByText("Orders by month")).toBeInTheDocument();
  });

  it("waits for its own task", async () => {
    const { onClose } = setup({
      task: createMockRemoteSyncTask({ id: 2, status: "successful" }),
    });

    await waitFor(() =>
      expect(
        fetchMock.callHistory.called("path:/api/ee/remote-sync/current-task"),
      ).toBe(true),
    );
    expect(screen.getByRole("progressbar")).toBeInTheDocument();
    expect(onClose).not.toHaveBeenCalled();
  });
});
