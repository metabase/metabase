import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCancelJobRunEndpoint,
  setupGetTransformEndpoint,
  setupListDagRunTransformRunsEndpoint,
  setupListDatabaseSchemasEndpoint,
  setupListJobRunTransformRunsEndpoint,
  setupListTransformGraphRunsEndpoint,
  setupListTransformsEndpoint,
  setupUserMetabotPermissionsEndpoint,
} from "__support__/server-mocks";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { Route } from "metabase/router";
import type { TransformGraphRun } from "metabase-types/api";
import {
  createMockListTransformGraphRunsResponse,
  createMockTransform,
  createMockTransformGraphRun,
  createMockTransformRunForJobRun,
  createMockTransformTarget,
} from "metabase-types/api/mocks";

import { TransformGraphRunListPage } from "./TransformGraphRunListPage";

const DATABASE_ID = 1;
const MEMBER_TRANSFORM_ID = 1;
const STANDALONE_TRANSFORM_ID = 20;

type SetupOpts = {
  runs?: TransformGraphRun[];
  initialRoute?: string;
};

function setup({
  runs = [],
  initialRoute = "/data-studio/transforms/runs",
}: SetupOpts = {}) {
  const transforms = [MEMBER_TRANSFORM_ID, STANDALONE_TRANSFORM_ID].map((id) =>
    createMockTransform({
      id,
      target: createMockTransformTarget({ database: DATABASE_ID }),
    }),
  );

  setupUserMetabotPermissionsEndpoint();
  setupListTransformsEndpoint(transforms);
  setupListTransformGraphRunsEndpoint(
    createMockListTransformGraphRunsResponse({
      data: runs,
      total: runs.length,
    }),
  );
  transforms.forEach((transform) => setupGetTransformEndpoint(transform));
  setupListDatabaseSchemasEndpoint(DATABASE_ID, []);
  mockGetBoundingClientRect({ width: 1200, height: 800 });

  const { router } = renderWithProviders(
    <Route
      path="/data-studio/transforms/runs"
      element={<TransformGraphRunListPage />}
    />,
    { withRouter: true, initialRoute },
  );

  return { router };
}

const JOB_RUN = createMockTransformGraphRun({
  run_type: "job",
  id: 101,
  entity_id: 1,
  name: "Hourly refresh",
  run_method: "cron",
});

const DAG_RUN = createMockTransformGraphRun({
  run_type: "dag",
  id: 202,
  entity_id: 12,
  name: "Customers deduped",
  direction: "upstream",
  transform_count: 5,
  status: "failed",
});

const TRANSFORM_RUN = createMockTransformGraphRun({
  run_type: "transform",
  id: 301,
  entity_id: STANDALONE_TRANSFORM_ID,
  name: "Products normalized",
});

describe("TransformGraphRunListPage", () => {
  it("renders job, DAG, and standalone runs with a Run name and Type", async () => {
    setup({ runs: [JOB_RUN, DAG_RUN, TRANSFORM_RUN] });

    expect(await screen.findByText("Hourly refresh")).toBeInTheDocument();
    expect(screen.getByText("4 dependencies")).toBeInTheDocument();
    expect(screen.getByText("Customers deduped")).toBeInTheDocument();
    expect(screen.getByText("Products normalized")).toBeInTheDocument();

    const table = screen.getByRole("treegrid", { name: "Runs" });
    expect(within(table).getByText("Job")).toBeInTheDocument();
    expect(within(table).getAllByText("Transformation")).toHaveLength(2);
  });

  it("shows the Detailed view switch unchecked in the grouped view", async () => {
    setup({ runs: [] });
    expect(await screen.findByLabelText("Detailed view")).not.toBeChecked();
  });

  it("preserves shared filters (and drops view-specific params) when toggling to the detailed view", async () => {
    const { router } = setup({
      runs: [],
      initialRoute:
        "/data-studio/transforms/runs?statuses=failed&transform-ids=7&start-time=2024-01-01&run-methods=cron&sort-column=start_time&sort-direction=desc&page=2",
    });

    await userEvent.click(await screen.findByLabelText("Detailed view"));

    const location = router?.location;
    expect(location?.pathname).toBe("/data-studio/transforms/runs/individual");

    const search = new URLSearchParams(location?.search);
    expect(search.getAll("statuses")).toEqual(["failed"]);
    expect(search.getAll("transform-ids")).toEqual(["7"]);
    expect(search.get("start-time")).toBe("2024-01-01");
    expect(search.getAll("run-methods")).toEqual(["cron"]);

    expect(search.has("sort-column")).toBe(false);
    expect(search.has("page")).toBe(false);
  });

  it("greys a deleted-entity run and hides the Transforms section for a deleted job", async () => {
    const deletedJobRun = createMockTransformGraphRun({
      run_type: "job",
      id: 103,
      entity_id: null,
      name: "Removed job",
      run_method: "cron",
    });
    setup({ runs: [deletedJobRun] });

    const name = await screen.findByText("Removed job");
    await userEvent.hover(name);
    expect(
      await screen.findByText("Removed job has been deleted"),
    ).toBeInTheDocument();

    await userEvent.click(name);
    const sidebar = await screen.findByTestId("transform-graph-run-sidebar");

    expect(within(sidebar).queryByText("Transforms")).not.toBeInTheDocument();
    expect(
      within(sidebar).queryByRole("link", { name: "View this job" }),
    ).not.toBeInTheDocument();
  });

  it("still shows member transforms for a DAG run whose seed transform was deleted", async () => {
    const deletedDagRun = createMockTransformGraphRun({
      run_type: "dag",
      id: 205,
      entity_id: null,
      name: "Removed seed",
      direction: "upstream",
      transform_count: 3,
      status: "succeeded",
    });
    setupListDagRunTransformRunsEndpoint(205, [
      createMockTransformRunForJobRun({
        id: 1,
        transform_name: "Orders cleaned",
        status: "succeeded",
      }),
    ]);
    setup({ runs: [deletedDagRun] });

    await userEvent.click(await screen.findByText("Removed seed"));

    const sidebar = await screen.findByTestId("transform-graph-run-sidebar");

    expect(within(sidebar).getByText("Transforms")).toBeInTheDocument();
    expect(
      await within(sidebar).findByText("Orders cleaned"),
    ).toBeInTheDocument();
  });

  it("drills into a DAG run's member transforms via the dag-run endpoint", async () => {
    setupListDagRunTransformRunsEndpoint(202, [
      createMockTransformRunForJobRun({
        id: 1,
        transform_name: "Orders cleaned",
        status: "succeeded",
      }),
      createMockTransformRunForJobRun({
        id: 2,
        transform_name: "Customers deduped",
        status: "failed",
        message: "boom",
      }),
    ]);
    setup({ runs: [DAG_RUN] });

    await userEvent.click(await screen.findByText("Customers deduped"));

    const sidebar = await screen.findByTestId("transform-graph-run-sidebar");
    expect(
      await within(sidebar).findByText("Orders cleaned"),
    ).toBeInTheDocument();

    expect(
      within(sidebar).getByRole("region", { name: "Error" }),
    ).toBeInTheDocument();

    expect(
      within(sidebar).getByRole("link", { name: "View this transform" }),
    ).toHaveAttribute("href", "/data-studio/transforms/12");
  });

  it("shows a standalone transform run as its own single member (no fetch)", async () => {
    setup({ runs: [TRANSFORM_RUN] });

    await userEvent.click(await screen.findByText("Products normalized"));

    const sidebar = await screen.findByTestId("transform-graph-run-sidebar");
    const member = within(sidebar).getByTestId("transform-run-item");
    expect(member).toHaveTextContent("Products normalized");
  });

  it("disables cancel with a permission tooltip for a run the user cannot cancel", async () => {
    const startedJob = createMockTransformGraphRun({
      run_type: "job",
      id: 103,
      entity_id: 3,
      name: "Weekly rollups",
      run_method: "cron",
      status: "started",
      can_cancel: false,
    });
    setupListJobRunTransformRunsEndpoint(3, 103, []);
    setup({ runs: [startedJob] });

    await userEvent.click(await screen.findByText("Weekly rollups"));

    const sidebar = await screen.findByTestId("transform-graph-run-sidebar");
    const button = within(sidebar).getByRole("button", { name: "Cancel run" });
    expect(button).toBeDisabled();
    await userEvent.hover(button);
    expect(await screen.findByRole("tooltip")).toHaveTextContent(
      "You don't have permission to cancel this run",
    );
  });

  it("cancels an in-progress job run via the job-run cancel endpoint", async () => {
    const startedJob = createMockTransformGraphRun({
      run_type: "job",
      id: 102,
      entity_id: 2,
      name: "Nightly rollups",
      run_method: "cron",
      status: "started",
    });
    setupListJobRunTransformRunsEndpoint(2, 102, [
      createMockTransformRunForJobRun({ id: 5, transform_name: "Step" }),
    ]);
    setupCancelJobRunEndpoint(2, 102);
    setup({ runs: [startedJob] });

    await userEvent.click(await screen.findByText("Nightly rollups"));

    const sidebar = await screen.findByTestId("transform-graph-run-sidebar");
    expect(
      within(sidebar).getByRole("link", { name: "View this job" }),
    ).toHaveAttribute("href", "/data-studio/transforms/jobs/2");

    await userEvent.click(
      within(sidebar).getByRole("button", { name: "Cancel run" }),
    );

    const dialog = await screen.findByRole("dialog");
    await userEvent.click(
      within(dialog).getByRole("button", { name: "Cancel run" }),
    );

    await waitFor(() => {
      expect(
        fetchMock.callHistory.called(
          "path:/api/transform-job/2/runs/102/cancel",
        ),
      ).toBe(true);
    });
  });
});
