import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupListDagRunTransformRunsEndpoint,
  setupListDagTransformsEndpoint,
  setupListTransformJobsEndpoint,
  setupListTransformTagsEndpoint,
  setupRunTransformDagEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { UndoListing } from "metabase/common/components/UndoListing";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import type {
  RunTransformDagResponse,
  Transform,
  TransformJob,
  TransformRunForJobRun,
  User,
} from "metabase-types/api";
import {
  createMockRemoteSyncWorktree,
  createMockTokenFeatures,
  createMockTransform,
  createMockTransformJob,
  createMockTransformRun,
  createMockTransformRunForJobRun,
  createMockTransformTarget,
  createMockUser,
} from "metabase-types/api/mocks";

import { RunSection } from "./RunSection";

const TRANSFORM_ID = 10;
const DAG_RUN_ID = 1;

const DEFAULT_DAG_MEMBERS: TransformRunForJobRun[] = [
  createMockTransformRunForJobRun({
    id: 1,
    transform_id: 2,
    status: "started",
  }),
];

type SetupOpts = {
  currentUser?: User;
  transform?: Transform;
  runDagResponse?: RunTransformDagResponse;
  dagMembers?: TransformRunForJobRun[];
  jobs?: TransformJob[];
  noTitle?: boolean;
  withRemoteSyncPlugin?: boolean;
};

function setup({
  currentUser = createMockUser(),
  transform,
  runDagResponse,
  dagMembers = DEFAULT_DAG_MEMBERS,
  jobs = [],
  noTitle,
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

  const testTransform =
    transform ?? createMockTransform({ id: TRANSFORM_ID, last_run: null });

  setupListTransformTagsEndpoint([]);
  setupListDagTransformsEndpoint(TRANSFORM_ID, [
    { id: 1, name: "Upstream A" },
    { id: 2, name: "Upstream B" },
    { id: TRANSFORM_ID, name: testTransform.name },
  ]);
  setupRunTransformDagEndpoint(TRANSFORM_ID, runDagResponse);
  setupListDagRunTransformRunsEndpoint(DAG_RUN_ID, dagMembers);
  setupListTransformJobsEndpoint(jobs);

  renderWithProviders(
    <>
      <RunSection transform={testTransform} noTitle={noTitle} />
      <UndoListing />
    </>,
    { storeInitialState: state },
  );
}

async function triggerUpstreamRun() {
  await userEvent.click(screen.getByTestId("run-options-button"));
  await userEvent.click(
    await screen.findByText("Run this and all upstream transforms"),
  );
  await screen.findByText("Upstream A");
  await userEvent.click(screen.getByRole("button", { name: "Run all" }));
}

describe("RunSection run button", () => {
  it("disables run and hides run options when transform cannot be run", () => {
    setup({
      transform: createMockTransform({
        id: TRANSFORM_ID,
        last_run: null,
        can_run: false,
      }),
    });

    expect(screen.getByTestId("run-button")).toBeDisabled();
    expect(screen.queryByTestId("run-options-button")).not.toBeInTheDocument();
  });

  it("explains why transform can't be run in worktree", async () => {
    setup({
      currentUser: createMockUser({ worktree: createMockRemoteSyncWorktree() }),
      withRemoteSyncPlugin: true,
      transform: createMockTransform({
        id: TRANSFORM_ID,
        last_run: null,
        can_run: false,
      }),
    });

    await userEvent.hover(screen.getByTestId("run-button"));

    expect(
      await screen.findByRole("tooltip", {
        name: "A transform can only run in a worktree when its target table has a remapping.",
      }),
    ).toBeInTheDocument();
  });

  it("shows no tooltip in worktree when transform can be run", async () => {
    setup({
      currentUser: createMockUser({ worktree: createMockRemoteSyncWorktree() }),
      withRemoteSyncPlugin: true,
      transform: createMockTransform({
        id: TRANSFORM_ID,
        last_run: null,
        can_run: true,
      }),
    });

    expect(screen.getByTestId("run-button")).toBeEnabled();
    await userEvent.hover(screen.getByTestId("run-button"));

    expect(screen.queryByRole("tooltip")).not.toBeInTheDocument();
  });

  it("shows no tooltip without reason for disabled run", async () => {
    setup({
      transform: createMockTransform({
        id: TRANSFORM_ID,
        last_run: null,
        can_run: false,
      }),
    });

    await userEvent.hover(screen.getByTestId("run-button"));

    expect(screen.queryByRole("tooltip")).not.toBeInTheDocument();
  });
});

describe("RunSection DAG run flow", () => {
  it("names the table that a run writes when the target has a remapping", () => {
    setup({
      transform: createMockTransform({
        target: createMockTransformTarget({ schema: "public", name: "orders" }),
        target_replacement: { schema: "staging", name: "orders_b" },
      }),
    });

    expect(screen.getByTestId("run-replacement")).toHaveTextContent(
      "Runs write to staging.orders_b instead of public.orders, because the table has a remapping.",
    );
  });

  it("does not mention a replacement when the target has no remapping", () => {
    setup({ transform: createMockTransform({ target_replacement: null }) });

    expect(
      screen.getByText("Run it on a schedule with tags"),
    ).toBeInTheDocument();
    expect(screen.queryByTestId("run-replacement")).not.toBeInTheDocument();
  });

  it("offers upstream and downstream run options", async () => {
    setup();
    await userEvent.click(screen.getByTestId("run-options-button"));

    expect(
      await screen.findByText("Run this and all upstream transforms"),
    ).toBeInTheDocument();
    expect(
      screen.getByText("Run this and all downstream transforms"),
    ).toBeInTheDocument();
  });

  it("previews the transforms and triggers a run-dag with the chosen direction", async () => {
    setup();
    await userEvent.click(screen.getByTestId("run-options-button"));
    await userEvent.click(
      await screen.findByText("Run this and all upstream transforms"),
    );

    expect(
      await screen.findByText("Run this and all upstream transforms?"),
    ).toBeInTheDocument();
    expect(await screen.findByText("Upstream A")).toBeInTheDocument();
    expect(screen.getByText("Upstream B")).toBeInTheDocument();

    await userEvent.click(screen.getByRole("button", { name: "Run all" }));

    await waitFor(() => {
      expect(
        fetchMock.callHistory.called(
          `path:/api/transform/${TRANSFORM_ID}/run-dag`,
        ),
      ).toBe(true);
    });
    const call = fetchMock.callHistory.lastCall(
      `path:/api/transform/${TRANSFORM_ID}/run-dag`,
    );
    const rawBody = call?.options?.body;
    const body = JSON.parse(typeof rawBody === "string" ? rawBody : "{}");
    expect(body.direction).toBe("upstream");
  });

  it("shows a scheduled state after triggering a DAG run", async () => {
    setup();
    await triggerUpstreamRun();

    expect(
      await screen.findByText("Scheduled to run as part of a reprocess run."),
    ).toBeInTheDocument();
  });

  it("stops showing the scheduled state once this transform's own run has completed mid-DAG", async () => {
    setup({
      transform: createMockTransform({
        id: TRANSFORM_ID,
        last_run: createMockTransformRun({
          status: "succeeded",
          end_time: null,
        }),
      }),
      dagMembers: [
        createMockTransformRunForJobRun({
          id: 1,
          transform_id: 2,
          status: "started",
        }),
        createMockTransformRunForJobRun({
          id: 2,
          transform_id: TRANSFORM_ID,
          status: "succeeded",
        }),
      ],
    });
    await triggerUpstreamRun();

    expect(
      await screen.findByText("Last ran successfully."),
    ).toBeInTheDocument();
    expect(
      screen.queryByText("Scheduled to run as part of a reprocess run."),
    ).not.toBeInTheDocument();
  });

  it("notifies the user and skips the scheduled state when nothing was run", async () => {
    setup({
      runDagResponse: { message: "DAG run started", dag_run_id: null },
    });
    await triggerUpstreamRun();

    expect(
      await screen.findByText(
        "A reprocess run for this transform is already in progress.",
      ),
    ).toBeInTheDocument();
    expect(
      screen.queryByText("Scheduled to run as part of a reprocess run."),
    ).not.toBeInTheDocument();
  });
});

describe("RunSection no active job note", () => {
  const TAG_ID = 5;
  const OTHER_TAG_ID = 6;
  const NOTE_TEXT = "No enabled job runs these tags.";

  const taggedTransform = createMockTransform({
    id: TRANSFORM_ID,
    last_run: null,
    tag_ids: [TAG_ID],
  });

  async function waitForJobsRequest() {
    await waitFor(() => {
      expect(fetchMock.callHistory.called("path:/api/transform-job")).toBe(
        true,
      );
    });
  }

  it("shows the note with a jobs link when no active job has any of the transform's tags", async () => {
    setup({
      transform: taggedTransform,
      jobs: [
        createMockTransformJob({ id: 1, active: false, tag_ids: [TAG_ID] }),
        createMockTransformJob({
          id: 2,
          active: true,
          tag_ids: [OTHER_TAG_ID],
        }),
      ],
    });

    expect(await screen.findByText(NOTE_TEXT)).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Go to jobs" })).toHaveAttribute(
      "href",
      "/data-studio/transforms/jobs",
    );
  });

  it("shows the note when the section renders without a title", async () => {
    setup({
      transform: taggedTransform,
      jobs: [
        createMockTransformJob({ id: 1, active: false, tag_ids: [TAG_ID] }),
      ],
      noTitle: true,
    });

    expect(await screen.findByText(NOTE_TEXT)).toBeInTheDocument();
  });

  it("hides the note when an active job has one of the transform's tags", async () => {
    setup({
      transform: taggedTransform,
      jobs: [
        createMockTransformJob({
          id: 1,
          active: true,
          tag_ids: [OTHER_TAG_ID, TAG_ID],
        }),
      ],
    });
    await waitForJobsRequest();

    expect(screen.queryByText(NOTE_TEXT)).not.toBeInTheDocument();
  });

  it("hides the note and does not fetch jobs when the transform has no tags", async () => {
    setup({
      transform: createMockTransform({
        id: TRANSFORM_ID,
        last_run: null,
        tag_ids: [],
      }),
    });
    await screen.findByText("This transform hasn't been run before.");

    expect(screen.queryByText(NOTE_TEXT)).not.toBeInTheDocument();
    expect(fetchMock.callHistory.called("path:/api/transform-job")).toBe(false);
  });
});

describe("RunSection run list link", () => {
  const SQL_TRANSFORM = createMockTransform({
    id: 2,
    name: "SQL transform",
    last_run: createMockTransformRun({ id: 102, status: "succeeded" }),
  });

  function setupWithRunListRoute() {
    setupListTransformTagsEndpoint([]);
    setupListTransformJobsEndpoint([]);

    const { router } = renderWithProviders(
      <>
        <Route
          path="/transform"
          element={<RunSection transform={SQL_TRANSFORM} />}
        />
        <Route path={Urls.transformRunList()} element={<div>Run list</div>} />
      </>,
      { withRouter: true, initialRoute: "/transform" },
    );
    return { router };
  }

  it("opens the run list filtered by the current transform", async () => {
    const { router } = setupWithRunListRoute();

    const link = screen.getByRole("link", { name: "See all runs" });
    expect(link).toHaveAttribute(
      "href",
      `/data-studio/transforms/runs/individual?transform-ids=${SQL_TRANSFORM.id}`,
    );
    await userEvent.click(link);

    expect(router?.location.pathname).toBe(Urls.transformRunList());
    expect(router?.location.search).toBe(`?transform-ids=${SQL_TRANSFORM.id}`);
  });
});
