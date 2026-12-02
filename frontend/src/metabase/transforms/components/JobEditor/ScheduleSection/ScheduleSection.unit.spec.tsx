import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupCancelJobRunEndpoint,
  setupGetTransformJobEndpoint,
  setupRunTransformJobEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import type { TransformJob, User } from "metabase-types/api";
import {
  createMockRemoteSyncWorktree,
  createMockTokenFeatures,
  createMockTransformJob,
  createMockTransformRun,
  createMockUser,
} from "metabase-types/api/mocks";

import { ScheduleSection } from "./ScheduleSection";

type SetupOpts = {
  currentUser?: User;
  job?: TransformJob;
  withRemoteSyncPlugin?: boolean;
};

function setup({
  currentUser = createMockUser(),
  job = createMockTransformJob(),
  withRemoteSyncPlugin = false,
}: SetupOpts = {}) {
  const state = createMockState({
    currentUser,
    settings: mockSettings({
      "token-features": createMockTokenFeatures({
        remote_sync: withRemoteSyncPlugin,
      }),
    }),
  });
  if (withRemoteSyncPlugin) {
    setupEnterpriseOnlyPlugin("remote_sync");
  }

  setupGetTransformJobEndpoint(job);
  setupRunTransformJobEndpoint(job.id);

  const onScheduleChange = jest.fn();
  const { rerender } = renderWithProviders(
    <ScheduleSection job={job} onScheduleChange={onScheduleChange} />,
    { storeInitialState: state },
  );

  return { rerender, onScheduleChange };
}

describe("ScheduleSection", () => {
  it("shows report timezone instead of system timezone for cron schedule", () => {
    const job = createMockTransformJob({
      ui_display_type: "cron/raw",
      schedule: "0 0 8 * * ? *",
    });
    setupGetTransformJobEndpoint(job);
    renderWithProviders(
      <ScheduleSection job={job} onScheduleChange={jest.fn()} />,
      {
        storeInitialState: createMockState({
          settings: mockSettings({
            "system-timezone": "Europe/Paris",
            "report-timezone-long": "Asia/Tokyo",
          }),
        }),
      },
    );

    expect(screen.getByText(/This job will run/)).toHaveTextContent(
      "Asia/Tokyo",
    );
  });

  it("shows report timezone instead of system timezone for daily schedule", () => {
    const job = createMockTransformJob({
      ui_display_type: "cron/builder",
      schedule: "0 0 8 * * ? *",
    });
    setupGetTransformJobEndpoint(job);
    renderWithProviders(
      <ScheduleSection job={job} onScheduleChange={jest.fn()} />,
      {
        storeInitialState: createMockState({
          settings: mockSettings({
            "system-timezone": "Europe/Paris",
            "report-timezone-long": "Asia/Tokyo",
          }),
        }),
      },
    );

    expect(screen.getByLabelText("Your Metabase timezone")).toHaveTextContent(
      "Asia/Tokyo",
    );
  });

  it("should allow to change the schedule", async () => {
    const { onScheduleChange } = setup({
      job: createMockTransformJob({ ui_display_type: "cron/raw" }),
    });
    const cronInput = screen.getByPlaceholderText("For example 5 0 * Aug ?");
    await userEvent.clear(cronInput);
    await userEvent.type(cronInput, "0/12 * * * ?");
    await userEvent.tab();
    expect(onScheduleChange).toHaveBeenCalledWith(
      "0 0/12 * * * ? *",
      "cron/raw",
    );
  });

  it("should allow to manually run a job", async () => {
    const { rerender, onScheduleChange } = setup();
    const timestamp = new Date().toISOString();

    await userEvent.click(screen.getByRole("button", { name: "Run now" }));
    rerender(
      <ScheduleSection
        job={createMockTransformJob({
          last_run: createMockTransformRun({
            status: "started",
            start_time: timestamp,
          }),
        })}
        onScheduleChange={onScheduleChange}
      />,
    );
    expect(
      await screen.findByRole("button", { name: "Running now…" }),
    ).toBeInTheDocument();

    rerender(
      <ScheduleSection
        job={createMockTransformJob({
          last_run: createMockTransformRun({
            status: "succeeded",
            start_time: timestamp,
            end_time: timestamp,
          }),
        })}
        onScheduleChange={onScheduleChange}
      />,
    );
    expect(
      await screen.findByRole("button", { name: "Ran successfully" }),
    ).toBeInTheDocument();
  });

  it("should not allow to run job in worktree", async () => {
    setup({
      currentUser: createMockUser({ worktree: createMockRemoteSyncWorktree() }),
      withRemoteSyncPlugin: true,
      job: createMockTransformJob({ can_execute: false }),
    });

    const runButton = screen.getByRole("button", { name: "Run now" });
    expect(runButton).toBeDisabled();
    await userEvent.hover(runButton);
    expect(
      await screen.findByRole("tooltip", {
        name: "Transform jobs can't be run in a worktree.",
      }),
    ).toBeInTheDocument();
  });

  it("should not allow to run job without tags", async () => {
    setup({ job: createMockTransformJob({ tag_ids: [], can_execute: false }) });

    const runButton = screen.getByRole("button", { name: "Run now" });
    expect(runButton).toBeDisabled();
    await userEvent.hover(runButton);
    expect(
      await screen.findByRole("tooltip", {
        name: "This job doesn't have tags to run.",
      }),
    ).toBeInTheDocument();
  });

  it("should show no tooltip without reason for disabled run", async () => {
    setup({
      job: createMockTransformJob({ tag_ids: [1], can_execute: false }),
    });

    const runButton = screen.getByRole("button", { name: "Run now" });
    expect(runButton).toBeDisabled();
    await userEvent.hover(runButton);
    expect(screen.queryByRole("tooltip")).not.toBeInTheDocument();
  });

  it("should show no tooltip in worktree when job can be run", async () => {
    setup({
      currentUser: createMockUser({ worktree: createMockRemoteSyncWorktree() }),
      withRemoteSyncPlugin: true,
      job: createMockTransformJob({ can_execute: true }),
    });

    const runButton = screen.getByRole("button", { name: "Run now" });
    expect(runButton).toBeEnabled();
    await userEvent.hover(runButton);
    expect(screen.queryByRole("tooltip")).not.toBeInTheDocument();
  });

  it("should allow cancelling a running job", async () => {
    const job = createMockTransformJob({
      id: 3,
      last_run: createMockTransformRun({ id: 42, status: "started" }),
    });
    setupCancelJobRunEndpoint(3, 42);
    setup({ job });

    await userEvent.click(screen.getByTestId("cancel-button"));
    await userEvent.click(
      await screen.findByRole("button", { name: "Cancel run" }),
    );

    await waitFor(() => {
      expect(
        fetchMock.callHistory.called(
          "path:/api/transform-job/3/runs/42/cancel",
        ),
      ).toBe(true);
    });
  });

  it("should handle job run failures", async () => {
    const { rerender, onScheduleChange } = setup();
    const timestamp = new Date().toISOString();

    await userEvent.click(screen.getByRole("button", { name: "Run now" }));
    rerender(
      <ScheduleSection
        job={createMockTransformJob({
          last_run: createMockTransformRun({
            status: "failed",
            start_time: timestamp,
            end_time: timestamp,
          }),
        })}
        onScheduleChange={onScheduleChange}
      />,
    );
    expect(
      await screen.findByRole("button", { name: "Run failed" }),
    ).toBeInTheDocument();
  });

  it("should handle job run timeouts", async () => {
    const { rerender, onScheduleChange } = setup();
    const timestamp = new Date().toISOString();

    await userEvent.click(screen.getByRole("button", { name: "Run now" }));
    rerender(
      <ScheduleSection
        job={createMockTransformJob({
          last_run: createMockTransformRun({
            status: "timeout",
            start_time: timestamp,
            end_time: timestamp,
          }),
        })}
        onScheduleChange={onScheduleChange}
      />,
    );
    expect(
      await screen.findByRole("button", { name: "Run failed" }),
    ).toBeInTheDocument();
  });
});
