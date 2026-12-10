import userEvent from "@testing-library/user-event";
import fetchMock, { type CallLog } from "fetch-mock";

import {
  setupDatabaseListEndpoint,
  setupUserMetabotPermissionsEndpoint,
} from "__support__/server-mocks";
import {
  setupDeleteTransformJobEndpoint,
  setupGetTransformJobEndpoint,
  setupListTransformJobTransformsEndpoint,
  setupListTransformJobsEndpoint,
  setupListTransformTagsEndpoint,
  setupUpdateTransformJobEndpoint,
} from "__support__/server-mocks/transform";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  act,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import type {
  RemoteSyncType,
  TransformJob,
  TransformJobId,
  TransformTag,
} from "metabase-types/api";
import {
  createMockDatabase,
  createMockTransformJob,
  createMockTransformTag,
  createMockUser,
  createMockUserPermissions,
} from "metabase-types/api/mocks";

import { JobPage } from "./JobPage";

const TRANSFORMS_DELAY = 1000;

type SetupOpts = {
  job?: TransformJob;
  tags?: TransformTag[];
  transformsDelay?: number;
  remoteSyncType?: RemoteSyncType;
};

const setup = ({
  job = createMockTransformJob({ id: 1, name: "My Job" }),
  tags = [],
  transformsDelay = 0,
  remoteSyncType,
}: SetupOpts = {}) => {
  setupGetTransformJobEndpoint(job);
  setupDatabaseListEndpoint([createMockDatabase()]);
  setupListTransformTagsEndpoint(tags);
  setupUserMetabotPermissionsEndpoint();
  setupListTransformJobTransformsEndpoint(job.id, [], {
    delay: transformsDelay,
  });

  const path = Urls.transformJob(job.id);
  renderWithProviders(
    <Route path="/data-studio/transforms/jobs/:jobId" element={<JobPage />} />,
    {
      withRouter: true,
      initialRoute: path,
      storeInitialState: createMockState({
        currentUser: createMockUser({
          is_superuser: true,
          permissions: createMockUserPermissions({
            can_access_transforms: true,
            can_create_transform_tags: remoteSyncType !== "read-only",
          }),
        }),
        settings: mockSettings({
          "git-sync-enabled": remoteSyncType != null,
          "git-sync-type": remoteSyncType ?? null,
        }),
      }),
    },
  );
};

describe("JobPage", () => {
  afterEach(() => {
    jest.useRealTimers();
  });

  it("renders the job details before the transform plan resolves", async () => {
    jest.useFakeTimers({ advanceTimers: true });
    setup({ transformsDelay: TRANSFORMS_DELAY });

    const header = await screen.findByTestId("jobs-header");
    expect(within(header).getByDisplayValue("My Job")).toBeInTheDocument();
    expect(screen.getByText("Transforms")).toBeInTheDocument();

    expect(
      screen.queryByText("There are no transforms for this job."),
    ).not.toBeInTheDocument();
    expect(screen.getByLabelText("Tags")).toBeEnabled();

    act(() => {
      jest.advanceTimersByTime(TRANSFORMS_DELAY);
    });

    expect(
      await screen.findByText("There are no transforms for this job."),
    ).toBeInTheDocument();
  });

  it("locks editing when user cannot edit job", async () => {
    setup({
      job: createMockTransformJob({ id: 1, name: "My Job", can_write: false }),
    });

    const header = await screen.findByTestId("jobs-header");
    expect(within(header).getByDisplayValue("My Job")).toBeDisabled();
    expect(screen.getByLabelText("Tags")).toBeDisabled();
  });
});

describe("JobPage tag creation with remote sync", () => {
  it("does not offer to create tag where synced content is read-only", async () => {
    setup({
      tags: [
        createMockTransformTag({
          id: 2,
          name: "daily",
          can_run: true,
          can_write: false,
        }),
      ],
      remoteSyncType: "read-only",
    });

    const tagInput = await screen.findByLabelText("Tags");
    expect(tagInput).toBeEnabled();
    await userEvent.type(tagInput, "dai");

    expect(
      await screen.findByRole("option", { name: /^daily/ }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("option", { name: /^Create dai/ }),
    ).not.toBeInTheDocument();
  });

  it("offers to create tag where synced content is read-write", async () => {
    setup({
      tags: [createMockTransformTag({ id: 2, name: "daily" })],
      remoteSyncType: "read-write",
    });

    const tagInput = await screen.findByLabelText("Tags");
    expect(tagInput).toBeEnabled();
    await userEvent.type(tagInput, "dai");

    expect(
      await screen.findByRole("option", { name: /^daily/ }),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("option", { name: /^Create dai/ }),
    ).toBeInTheDocument();
  });
});

// The built-in jobs and tags seeded by the backend (057_update_migrations.yaml),
// see test/metabase/transforms_rest/api/transform_job_test.clj
const BUILT_IN_JOBS = [
  createMockTransformJob({
    id: 1,
    name: "Hourly job",
    schedule: "0 0 * * * ? *",
    ui_display_type: "cron/builder",
  }),
  createMockTransformJob({
    id: 2,
    name: "Daily job",
    schedule: "0 0 0 * * ? *",
    ui_display_type: "cron/builder",
  }),
  createMockTransformJob({
    id: 3,
    name: "Weekly job",
    schedule: "0 0 0 ? * 1 *",
    ui_display_type: "cron/builder",
  }),
  createMockTransformJob({
    id: 4,
    name: "Monthly job",
    schedule: "0 0 0 1 * ? *",
    ui_display_type: "cron/builder",
  }),
];

const BUILT_IN_TAGS = [
  createMockTransformTag({ id: 1, name: "hourly" }),
  createMockTransformTag({ id: 2, name: "daily" }),
  createMockTransformTag({ id: 3, name: "weekly" }),
  createMockTransformTag({ id: 4, name: "monthly" }),
];

const parseBody = (call: CallLog): unknown =>
  JSON.parse(String(call.options.body ?? "{}"));

const isRecord = (value: unknown): value is Record<string, unknown> =>
  typeof value === "object" && value !== null;

function toJobPatch(body: unknown): Partial<TransformJob> {
  if (!isRecord(body)) {
    return {};
  }
  const patch: Partial<TransformJob> = {};
  if (typeof body.name === "string") {
    patch.name = body.name;
  }
  if (typeof body.schedule === "string") {
    patch.schedule = body.schedule;
  }
  if (body.ui_display_type === "cron/builder") {
    patch.ui_display_type = "cron/builder";
  }
  if (body.ui_display_type === "cron/raw") {
    patch.ui_display_type = "cron/raw";
  }
  if (Array.isArray(body.tag_ids)) {
    patch.tag_ids = body.tag_ids.map(Number);
  }
  if (typeof body.active === "boolean") {
    patch.active = body.active;
  }
  return patch;
}

/**
 * An in-memory stand-in for the transform job endpoints. Each handler changes
 * the stored jobs itself, so the UI only shows a change after the request that
 * makes it.
 */
function setupJobsServer(initialJobs: TransformJob[]) {
  let jobs = [...initialJobs];
  const findJob = (id: TransformJobId) => jobs.find((job) => job.id === id);

  setupListTransformJobsEndpoint(() => jobs);
  initialJobs.forEach((initialJob) => {
    setupGetTransformJobEndpoint(
      initialJob,
      () => findJob(initialJob.id) ?? 404,
    );
    setupUpdateTransformJobEndpoint(initialJob, (call) => {
      const job = findJob(initialJob.id);
      if (job == null) {
        return 404;
      }
      const updatedJob = { ...job, ...toJobPatch(parseBody(call)) };
      jobs = jobs.map((job) => (job.id === updatedJob.id ? updatedJob : job));
      return updatedJob;
    });
    setupDeleteTransformJobEndpoint(initialJob.id, () => {
      if (findJob(initialJob.id) == null) {
        return 404;
      }
      jobs = jobs.filter(({ id }) => id !== initialJob.id);
      return 204;
    });
  });
}

function setupWithJobsServer({ job }: { job: TransformJob }) {
  setupDatabaseListEndpoint([createMockDatabase()]);
  setupListTransformTagsEndpoint(BUILT_IN_TAGS);
  setupUserMetabotPermissionsEndpoint();
  setupListTransformJobTransformsEndpoint(job.id, []);
  setupJobsServer([job]);

  const { router } = renderWithProviders(
    <>
      <Route path={Urls.transformJobList()} element={<div>Job list</div>} />
      <Route path="/data-studio/transforms/jobs/:jobId" element={<JobPage />} />
    </>,
    {
      withRouter: true,
      withUndos: true,
      initialRoute: Urls.transformJob(job.id),
    },
  );
  return { router };
}

function getUpdateRequestBodies(jobId: TransformJobId) {
  return fetchMock.callHistory
    .calls(`path:/api/transform-job/${jobId}`, { method: "PUT" })
    .map(parseBody);
}

const getSchedulePicker = () => within(screen.getByTestId("schedule-picker"));

async function findToast(message: string) {
  const toast = await screen.findByTestId("toast-undo");
  expect(within(toast).getByText(message)).toBeInTheDocument();
  await userEvent.click(within(toast).getByLabelText("close icon"));
  await waitFor(() =>
    expect(screen.queryByTestId("toast-undo")).not.toBeInTheDocument(),
  );
}

/**
 * Closes the tag dropdown, so that the only tag names left on the page are the
 * pills of the selected tags.
 */
async function expectSelectedTags(selectedTagNames: string[]) {
  await userEvent.keyboard("{Escape}");
  await waitFor(() =>
    expect(screen.queryByRole("option")).not.toBeInTheDocument(),
  );
  for (const { name } of BUILT_IN_TAGS) {
    if (selectedTagNames.includes(name)) {
      expect(await screen.findByText(name)).toBeInTheDocument();
    } else {
      expect(screen.queryByText(name)).not.toBeInTheDocument();
    }
  }
}

describe("JobPage built-in jobs", () => {
  it.each([
    ["Hourly job", "hourly"],
    ["Daily job", "daily"],
    ["Weekly job", "weekly"],
    ["Monthly job", "monthly"],
  ])("shows the frequency of the %s", async (jobName, frequency) => {
    const job = BUILT_IN_JOBS.find(({ name }) => name === jobName);
    if (job == null) {
      throw new Error(`Unknown job ${jobName}`);
    }
    setup({ job });
    await screen.findByTestId("schedule-picker");
    expect(getSchedulePicker().getByLabelText("Frequency")).toHaveValue(
      frequency,
    );
  });
});

describe("JobPage custom jobs", () => {
  it("shows the cron schedule and the tags of a job", async () => {
    setupWithJobsServer({
      job: createMockTransformJob({
        id: 8,
        name: "Job",
        schedule: "0 0 * * * ? *",
        ui_display_type: "cron/raw",
        tag_ids: [2],
      }),
    });

    expect(await screen.findByPlaceholderText("Name")).toHaveValue("Job");
    expect(screen.getByPlaceholderText("For example 5 0 * Aug ?")).toHaveValue(
      "0 * * * ?",
    );
    expect(
      screen.getByText(/This job will run every hour/),
    ).toBeInTheDocument();
    expect(await screen.findByText("daily")).toBeInTheDocument();
    expect(screen.queryByText("hourly")).not.toBeInTheDocument();
  });
});

describe("JobPage editing", () => {
  const job = createMockTransformJob({
    id: 7,
    name: "New job",
    schedule: "0 0 0 * * ? *",
    ui_display_type: "cron/builder",
    tag_ids: [],
  });

  it("edits the schedule, name, and tags of a job and deletes it", async () => {
    const { router } = setupWithJobsServer({ job });

    // a job without transforms does not render the transforms table
    expect(
      await screen.findByText("There are no transforms for this job."),
    ).toBeInTheDocument();
    expect(screen.queryByLabelText("Job transforms")).not.toBeInTheDocument();

    // change the schedule
    await userEvent.click(getSchedulePicker().getByLabelText("Frequency"));
    await userEvent.click(
      await screen.findByRole("option", { name: "weekly" }),
    );
    await waitFor(() =>
      expect(getUpdateRequestBodies(job.id)).toEqual([
        { schedule: "0 0 0 ? * 2 *", ui_display_type: "cron/builder" },
      ]),
    );
    await findToast("Job schedule updated");
    expect(getSchedulePicker().getByLabelText("Frequency")).toHaveValue(
      "weekly",
    );

    // change the name
    const nameInput = screen.getByPlaceholderText("Name");
    await userEvent.clear(nameInput);
    await userEvent.type(nameInput, "New name");
    await userEvent.tab();
    await waitFor(() =>
      expect(getUpdateRequestBodies(job.id).slice(1)).toEqual([
        { name: "New name" },
      ]),
    );
    await findToast("Job name updated");
    expect(screen.getByPlaceholderText("Name")).toHaveValue("New name");

    // add and remove tags
    await userEvent.click(screen.getByPlaceholderText("Add tags"));
    await userEvent.click(
      await screen.findByRole("option", { name: /^hourly/ }),
    );
    await waitFor(() =>
      expect(getUpdateRequestBodies(job.id).slice(2)).toEqual([
        { tag_ids: [1] },
      ]),
    );
    await expectSelectedTags(["hourly"]);

    await userEvent.click(screen.getByPlaceholderText("Add tags"));
    await userEvent.click(
      await screen.findByRole("option", { name: /^daily/ }),
    );
    await waitFor(() =>
      expect(getUpdateRequestBodies(job.id).slice(3)).toEqual([
        { tag_ids: [1, 2] },
      ]),
    );
    await expectSelectedTags(["hourly", "daily"]);

    await userEvent.type(
      screen.getByPlaceholderText("Add tags"),
      "{backspace}",
    );
    await waitFor(() =>
      expect(getUpdateRequestBodies(job.id).slice(4)).toEqual([
        { tag_ids: [1] },
      ]),
    );
    await expectSelectedTags(["hourly"]);

    // delete the job
    const header = screen.getByTestId("jobs-header");
    await userEvent.click(within(header).getByLabelText("Job options"));
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Delete/ }),
    );
    const modal = await screen.findByRole("dialog");
    await userEvent.click(
      within(modal).getByRole("button", { name: "Delete job" }),
    );

    await waitFor(() =>
      expect(router?.location.pathname).toBe(Urls.transformJobList()),
    );
    expect(
      fetchMock.callHistory.calls(`path:/api/transform-job/${job.id}`, {
        method: "DELETE",
      }),
    ).toHaveLength(1);
  });

  it("goes back to the job list from the Jobs breadcrumb", async () => {
    const { router } = setupWithJobsServer({ job });

    const header = await screen.findByTestId("jobs-header");
    await userEvent.click(within(header).getByRole("link", { name: "Jobs" }));

    await waitFor(() =>
      expect(router?.location.pathname).toBe(Urls.transformJobList()),
    );
  });

  it("disables and re-enables the job from the job options menu", async () => {
    setupWithJobsServer({ job: { ...job, active: true } });

    const header = await screen.findByTestId("jobs-header");
    const editor = screen.getByTestId("transforms-job-editor");
    expect(within(editor).queryByText("Disabled")).not.toBeInTheDocument();

    await userEvent.click(within(header).getByLabelText("Job options"));
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Disable$/ }),
    );
    await waitFor(() =>
      expect(getUpdateRequestBodies(job.id)).toEqual([{ active: false }]),
    );
    await findToast("Job disabled");
    expect(await within(editor).findByText("Disabled")).toBeInTheDocument();

    await userEvent.click(within(header).getByLabelText("Job options"));
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Re-enable$/ }),
    );
    await waitFor(() =>
      expect(getUpdateRequestBodies(job.id).slice(1)).toEqual([
        { active: true },
      ]),
    );
    await findToast("Job enabled");
    await waitFor(() =>
      expect(within(editor).queryByText("Disabled")).not.toBeInTheDocument(),
    );
  });
});
