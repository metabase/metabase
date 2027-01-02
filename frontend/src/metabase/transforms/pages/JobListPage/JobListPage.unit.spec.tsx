import userEvent from "@testing-library/user-event";
import fetchMock, { type CallLog } from "fetch-mock";
import { Fragment, type ReactNode } from "react";

import {
  setupBulkUpdateTransformJobsActiveEndpoint,
  setupDeleteTransformJobEndpoint,
  setupGetTransformJobEndpoint,
  setupListTransformJobsEndpoint,
  setupUpdateTransformJobEndpoint,
  setupUserMetabotPermissionsEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state/state";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import type { TransformJob, TransformJobId } from "metabase-types/api";
import {
  createMockTokenFeatures,
  createMockTransformJob,
  createMockUser,
} from "metabase-types/api/mocks";

import { JobListPage } from "./JobListPage";

type MockTreeTableRow = {
  id: string;
  original: TransformJob;
  getVisibleCells: () => Array<{
    id: string;
    column: { columnDef: { cell?: unknown } };
    getContext: () => unknown;
  }>;
};

type MockTreeTableInstance = {
  table: { getRowModel: () => { rows: MockTreeTableRow[] } };
};

jest.mock("metabase/ui/components/data-display/TreeTable/TreeTable", () => {
  const { flexRender } = jest.requireActual("@tanstack/react-table");
  return {
    TreeTable: ({
      instance,
      emptyState,
      renderRowLink,
    }: {
      instance: MockTreeTableInstance;
      emptyState: ReactNode;
      renderRowLink: (
        row: MockTreeTableRow,
        props: { className: string; children: ReactNode },
      ) => ReactNode;
    }) => {
      const rows = instance.table.getRowModel().rows;
      if (rows.length === 0) {
        return <div data-testid="tree-table-mock">{emptyState}</div>;
      }
      return (
        <div data-testid="tree-table-mock">
          {rows.map((row) => (
            <Fragment key={row.id}>
              {renderRowLink(row, {
                className: "",
                children: (
                  <div data-testid="job-row" data-job-id={row.original.id}>
                    {row.getVisibleCells().map((cell) => (
                      <div key={cell.id} data-testid={`job-cell-${cell.id}`}>
                        {flexRender(
                          cell.column.columnDef.cell,
                          cell.getContext(),
                        )}
                      </div>
                    ))}
                  </div>
                ),
              })}
            </Fragment>
          ))}
        </div>
      );
    },
  };
});

type SetupOpts = {
  jobs: TransformJob[];
  isAdmin?: boolean;
  isDataAnalyst?: boolean;
  isRemoteSyncReadOnly?: boolean;
};

async function setup({
  jobs,
  isAdmin = false,
  isDataAnalyst = true,
  isRemoteSyncReadOnly = false,
}: SetupOpts) {
  setupUserMetabotPermissionsEndpoint();
  setupListTransformJobsEndpoint(jobs);
  jobs.forEach(setupUpdateTransformJobEndpoint);
  jobs.forEach((job) => setupDeleteTransformJobEndpoint(job.id));

  const path = Urls.transformJobList();
  const { router } = renderWithProviders(
    <Route path={path} element={<JobListPage />} />,
    {
      withRouter: true,
      initialRoute: path,
      storeInitialState: createMockState({
        currentUser: createMockUser({
          is_superuser: isAdmin,
          is_data_analyst: isDataAnalyst,
        }),
        settings: mockSettings({
          "token-features": createMockTokenFeatures({
            advanced_permissions: true,
          }),
          "git-sync-enabled": isRemoteSyncReadOnly,
          "git-sync-type": isRemoteSyncReadOnly ? "read-only" : "read-write",
        }),
      }),
    },
  );

  await screen.findByTestId("tree-table-mock");
  return { router };
}

async function findRow(jobId: number) {
  const rows = await screen.findAllByTestId("job-row");
  return rows.find((row) => row.dataset.jobId === String(jobId))!;
}

describe("JobListPage", () => {
  it("disables New with permission tooltip for user who cannot create jobs", async () => {
    await setup({ jobs: [], isDataAnalyst: false });
    const button = screen.getByRole("button", { name: /New/ });
    expect(button).toBeDisabled();
    expect(screen.queryByRole("link", { name: /New/ })).not.toBeInTheDocument();
    await userEvent.hover(button);
    expect(await screen.findByRole("tooltip")).toHaveTextContent(
      "You don't have permission to create jobs",
    );
  });

  it("offers New as link where synced content is read-only", async () => {
    await setup({ jobs: [], isRemoteSyncReadOnly: true });
    expect(screen.getByRole("link", { name: /New/ })).toHaveAttribute(
      "href",
      Urls.newTransformJob(),
    );
  });

  it("offers New as link for user who can create jobs", async () => {
    await setup({ jobs: [] });
    expect(screen.getByRole("link", { name: /New/ })).toHaveAttribute(
      "href",
      Urls.newTransformJob(),
    );
  });

  it("hides the bulk-action menu for admins when there are no jobs", async () => {
    await setup({ jobs: [], isAdmin: true });
    expect(screen.queryByLabelText("ellipsis icon")).not.toBeInTheDocument();
  });

  it("renders a Disabled badge only on disabled rows", async () => {
    await setup({
      jobs: [
        createMockTransformJob({ id: 1, name: "Enabled job", active: true }),
        createMockTransformJob({ id: 2, name: "Disabled job", active: false }),
      ],
    });

    const enabledRow = await findRow(1);
    const disabledRow = await findRow(2);
    expect(within(enabledRow).queryByText("Disabled")).not.toBeInTheDocument();
    expect(within(disabledRow).getByText("Disabled")).toBeInTheDocument();
  });

  it("links each row to the job's detail page", async () => {
    await setup({ jobs: [createMockTransformJob({ id: 1, name: "Nightly" })] });

    expect(screen.getByRole("link", { name: /Nightly/ })).toHaveAttribute(
      "href",
      Urls.transformJob(1),
    );
  });

  it("opens the row action menu without navigating to the detail page", async () => {
    const { router } = await setup({
      jobs: [createMockTransformJob({ id: 1, name: "Job", active: true })],
      isAdmin: true,
    });

    const row = await findRow(1);
    await userEvent.click(within(row).getByLabelText("ellipsis icon"));

    expect(
      await screen.findByRole("menuitem", { name: /Disable/ }),
    ).toBeInTheDocument();
    expect(router?.location.pathname).toBe(Urls.transformJobList());
  });

  it("disables a job from the row action menu without navigating", async () => {
    const { router } = await setup({
      jobs: [createMockTransformJob({ id: 1, name: "Job", active: true })],
      isAdmin: true,
    });

    const row = await findRow(1);
    await userEvent.click(within(row).getByLabelText("ellipsis icon"));
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Disable/ }),
    );

    await waitFor(() => {
      expect(
        fetchMock.callHistory.lastCall("path:/api/transform-job/1", {
          method: "PUT",
        }),
      ).toBeDefined();
    });
    const call = fetchMock.callHistory.lastCall("path:/api/transform-job/1", {
      method: "PUT",
    });
    expect(await call?.request?.json()).toEqual({ active: false });
    expect(router?.location.pathname).toBe(Urls.transformJobList());
  });

  it("deletes a job from the row action menu without visiting the detail page", async () => {
    const { router } = await setup({
      jobs: [createMockTransformJob({ id: 1, name: "Job", active: true })],
      isAdmin: true,
    });
    const visited: string[] = [];
    router?.onLocationChange((location) => visited.push(location.pathname));

    const row = await findRow(1);
    await userEvent.click(within(row).getByLabelText("ellipsis icon"));
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Delete/ }),
    );
    await userEvent.click(screen.getByRole("button", { name: "Delete job" }));

    await waitFor(() => {
      expect(
        fetchMock.callHistory.lastCall("path:/api/transform-job/1", {
          method: "DELETE",
        }),
      ).toBeDefined();
    });
    expect(visited.some((path) => path.includes("/jobs/1"))).toBe(false);
  });

  it("does not open the job when clicking inside its delete modal", async () => {
    const { router } = await setup({
      jobs: [createMockTransformJob({ id: 1, name: "Job", active: true })],
      isAdmin: true,
    });

    const row = await findRow(1);
    await userEvent.click(within(row).getByLabelText("ellipsis icon"));
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Delete/ }),
    );
    await userEvent.click(await screen.findByText("Delete this job?"));

    expect(screen.getByRole("dialog")).toBeInTheDocument();
    expect(router?.location.pathname).toBe(Urls.transformJobList());
  });

  it("hides row action menu for users who cannot edit job", async () => {
    await setup({
      jobs: [
        createMockTransformJob({
          id: 1,
          name: "Job",
          active: true,
          can_write: false,
        }),
      ],
      isAdmin: false,
    });

    const row = await findRow(1);
    expect(
      within(row).queryByLabelText("ellipsis icon"),
    ).not.toBeInTheDocument();
  });

  it("hides the bulk-action menu for non-admin users even with jobs", async () => {
    await setup({
      jobs: [
        createMockTransformJob({
          id: 1,
          name: "Job A",
          active: true,
          can_write: false,
        }),
        createMockTransformJob({
          id: 2,
          name: "Job B",
          active: true,
          can_write: false,
        }),
      ],
      isAdmin: false,
    });

    expect(screen.queryByLabelText("ellipsis icon")).not.toBeInTheDocument();
  });
});

const parseBody = (call: CallLog): unknown =>
  JSON.parse(String(call.options.body ?? "{}"));

const isRecord = (value: unknown): value is Record<string, unknown> =>
  typeof value === "object" && value !== null;

const getJobId = (call: CallLog) =>
  Number(new URL(call.url).pathname.split("/").pop());

/**
 * An in-memory stand-in for the transform job endpoints. Each handler changes
 * the stored jobs itself, so the UI only shows a change after the request that
 * makes it.
 */
function setupJobsServer(initialJobs: TransformJob[]) {
  let jobs = [...initialJobs];
  const findJob = (id: TransformJobId) => jobs.find((job) => job.id === id);

  setupListTransformJobsEndpoint(() => jobs);
  setupBulkUpdateTransformJobsActiveEndpoint((call) => {
    const body = parseBody(call);
    if (!isRecord(body) || typeof body.active !== "boolean") {
      return 400;
    }
    const { active } = body;
    jobs = jobs.map((job) => ({ ...job, active }));
    return { updated: jobs.length, failed: 0 };
  });
  initialJobs.forEach((initialJob) => {
    setupGetTransformJobEndpoint(
      initialJob,
      () => findJob(initialJob.id) ?? 404,
    );
    setupUpdateTransformJobEndpoint(initialJob, (call) => {
      const job = findJob(initialJob.id);
      const body = parseBody(call);
      if (job == null || !isRecord(body) || typeof body.active !== "boolean") {
        return 404;
      }
      const updatedJob = { ...job, active: body.active };
      jobs = jobs.map((job) => (job.id === updatedJob.id ? updatedJob : job));
      return updatedJob;
    });
    setupDeleteTransformJobEndpoint(initialJob.id, () => {
      if (findJob(initialJob.id) == null) {
        return 404;
      }
      jobs = jobs.filter((job) => job.id !== initialJob.id);
      return 204;
    });
  });
}

function setupWithJobsServer(jobs: TransformJob[]) {
  setupUserMetabotPermissionsEndpoint();
  setupJobsServer(jobs);

  const path = Urls.transformJobList();
  const { router } = renderWithProviders(
    <>
      <Route path={path} element={<JobListPage />} />
      <Route path={Urls.newTransformJob()} element={<div>New job page</div>} />
      <Route
        path="/data-studio/transforms/jobs/:jobId"
        element={<div>Job page</div>}
      />
    </>,
    {
      withRouter: true,
      withUndos: true,
      initialRoute: path,
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: true }),
      }),
    },
  );
  return { router };
}

function getJobUpdateRequests() {
  return fetchMock.callHistory
    .calls("express:/api/transform-job/:id", { method: "PUT" })
    .filter((call) => !call.url.endsWith("/active"))
    .map((call) => ({ id: getJobId(call), body: parseBody(call) }));
}

function getBulkUpdateRequestBodies() {
  return fetchMock.callHistory
    .calls("path:/api/transform-job/active", { method: "PUT" })
    .map(parseBody);
}

async function findToast(message: string) {
  const toast = await screen.findByTestId("toast-undo");
  expect(within(toast).getByText(message)).toBeInTheDocument();
  await userEvent.click(within(toast).getByLabelText("close icon"));
  await waitFor(() =>
    expect(screen.queryByTestId("toast-undo")).not.toBeInTheDocument(),
  );
}

async function expectDisabledBadges(expected: Record<number, boolean>) {
  for (const [jobId, isDisabled] of Object.entries(expected)) {
    await waitFor(async () => {
      const row = await findRow(Number(jobId));
      if (isDisabled) {
        expect(within(row).getByText("Disabled")).toBeInTheDocument();
      } else {
        expect(within(row).queryByText("Disabled")).not.toBeInTheDocument();
      }
    });
  }
}

async function clickRowMenuItem(jobId: number, name: string) {
  const row = await findRow(jobId);
  await userEvent.click(within(row).getByLabelText("Job options"));
  await userEvent.click(
    await screen.findByRole("menuitem", { name: new RegExp(`${name}$`) }),
  );
}

async function openBulkActionsMenu() {
  await userEvent.click(await screen.findByLabelText("More job options"));
}

describe("JobListPage active flag", () => {
  const jobA = createMockTransformJob({ id: 1, name: "Job A", active: true });
  const jobB = createMockTransformJob({ id: 2, name: "Job B", active: true });

  it("disables and re-enables a job from its row menu without leaving the list", async () => {
    const { router } = setupWithJobsServer([jobA, jobB]);
    await expectDisabledBadges({ [jobA.id]: false, [jobB.id]: false });

    await clickRowMenuItem(jobB.id, "Disable");
    await waitFor(() =>
      expect(getJobUpdateRequests()).toEqual([
        { id: jobB.id, body: { active: false } },
      ]),
    );
    await findToast("Job disabled");
    expect(router?.location.pathname).toBe(Urls.transformJobList());
    await expectDisabledBadges({ [jobA.id]: false, [jobB.id]: true });

    await clickRowMenuItem(jobB.id, "Re-enable");
    await waitFor(() =>
      expect(getJobUpdateRequests().slice(1)).toEqual([
        { id: jobB.id, body: { active: true } },
      ]),
    );
    await findToast("Job enabled");
    expect(router?.location.pathname).toBe(Urls.transformJobList());
    await expectDisabledBadges({ [jobA.id]: false, [jobB.id]: false });
  });

  it("opens the job page when a row is clicked", async () => {
    const { router } = setupWithJobsServer([jobA, jobB]);

    await userEvent.click(await findRow(jobB.id));

    await waitFor(() =>
      expect(router?.location.pathname).toBe(Urls.transformJob(jobB.id)),
    );
  });

  it("removes a deleted job from the list", async () => {
    setupWithJobsServer([jobA, jobB]);

    await clickRowMenuItem(jobB.id, "Delete");
    await userEvent.click(
      within(await screen.findByRole("dialog")).getByRole("button", {
        name: "Delete job",
      }),
    );

    await waitFor(() =>
      expect(screen.queryByText("Job B")).not.toBeInTheDocument(),
    );
    expect(await findRow(jobA.id)).toBeInTheDocument();
  });

  it("opens the new job page from the New link", async () => {
    const { router } = setupWithJobsServer([jobA]);

    await userEvent.click(await screen.findByRole("link", { name: /New/ }));

    await waitFor(() =>
      expect(router?.location.pathname).toBe(Urls.newTransformJob()),
    );
  });

  it("shows the badges of every row after disabling and re-enabling all jobs", async () => {
    setupWithJobsServer([jobA, jobB]);
    await expectDisabledBadges({ [jobA.id]: false, [jobB.id]: false });

    await openBulkActionsMenu();
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Disable all$/ }),
    );
    await userEvent.click(
      within(await screen.findByRole("dialog")).getByRole("button", {
        name: "Disable all",
      }),
    );
    await waitFor(() =>
      expect(getBulkUpdateRequestBodies()).toEqual([{ active: false }]),
    );
    await expectDisabledBadges({ [jobA.id]: true, [jobB.id]: true });

    await openBulkActionsMenu();
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Re-enable all$/ }),
    );
    await waitFor(() =>
      expect(getBulkUpdateRequestBodies().slice(1)).toEqual([{ active: true }]),
    );
    await expectDisabledBadges({ [jobA.id]: false, [jobB.id]: false });
  });
});
