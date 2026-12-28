import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCardEndpoints,
  setupDatabaseEndpoints,
  setupListDagRunTransformRunsEndpoint,
  setupListDagTransformsEndpoint,
  setupListTransformJobsEndpoint,
  setupListTransformTagsEndpoint,
  setupRunTransformDagEndpoint,
  setupRunTransformEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { act, renderWithProviders, screen, waitFor } from "__support__/ui";
import { cardApi } from "metabase/api";
import { UndoListing } from "metabase/common/components/UndoListing";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type {
  DatabaseFeature,
  DatabaseSettings,
  RunTransformDagResponse,
  Transform,
  TransformJob,
  TransformRunForJobRun,
  User,
} from "metabase-types/api";
import {
  createMockCard,
  createMockDatabase,
  createMockRemoteSyncWorktree,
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

const CARD_ID = 5;

const WORKTREE_USER = createMockUser({
  worktree: createMockRemoteSyncWorktree(),
});

const DISABLED_TRANSFORM = createMockTransform({
  id: TRANSFORM_ID,
  last_run: null,
  can_run: false,
  source: {
    type: "query",
    query: Lib.createTestJsQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
  },
  target: createMockTransformTarget({ database: 2 }),
});

type SetupOpts = {
  currentUser?: User;
  transform?: Transform;
  runDagResponse?: RunTransformDagResponse;
  dagMembers?: TransformRunForJobRun[];
  jobs?: TransformJob[];
  noTitle?: boolean;
  databaseSettings?: DatabaseSettings;
  databaseFeatures?: DatabaseFeature[];
};

function setup({
  currentUser = createMockUser(),
  transform,
  runDagResponse,
  dagMembers = DEFAULT_DAG_MEMBERS,
  jobs = [],
  noTitle,
  databaseSettings = {},
  databaseFeatures = ["schemas"],
}: SetupOpts = {}) {
  const state = createMockState({
    currentUser,
    settings: mockSettings(),
  });
  setupDatabaseEndpoints(
    createMockDatabase({
      id: 1,
      settings: databaseSettings,
      features: databaseFeatures,
    }),
  );
  setupCardEndpoints(createMockCard({ id: CARD_ID }));
  setupRunTransformEndpoint(TRANSFORM_ID, {
    message: "Transform run started",
    run_id: 1,
  });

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

  const { store } = renderWithProviders(
    <>
      <RunSection transform={testTransform} noTitle={noTitle} />
      <UndoListing />
    </>,
    { storeInitialState: state },
  );

  const loadCard = () =>
    act(async () => {
      await store.dispatch(cardApi.endpoints.getCard.initiate({ id: CARD_ID }));
    });

  return { loadCard };
}

function getCardCalls() {
  return fetchMock.callHistory.calls(`path:/api/card/${CARD_ID}`);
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

  it.each([
    {
      description: "table remapping is off for the database",
      settings: {},
      reason:
        "Table remapping is turned off for the target database. An admin can turn it on in the settings of the database.",
    },
    {
      description: "table remapping was turned off for the database again",
      settings: {
        "database-transform-table-remapping-enabled": false,
        "database-transform-table-remapping-schema": "mb_dev",
      },
      reason:
        "Table remapping is turned off for the target database. An admin can turn it on in the settings of the database.",
    },
    {
      description: "the database does not support schemas",
      settings: {},
      features: [],
      reason:
        "Transforms can't write to this database in a worktree, because the database doesn't support schemas.",
    },
    {
      description: "the database has no schema for replacement tables",
      settings: { "database-transform-table-remapping-enabled": true },
      reason:
        "No schema for replacement tables is chosen for the target database. An admin can choose one in the settings of the database.",
    },
  ])(
    "explains a disabled run in a worktree when $description",
    async (testCase) => {
      setup({
        currentUser: WORKTREE_USER,
        transform: DISABLED_TRANSFORM,
        databaseSettings: testCase.settings,
        databaseFeatures: testCase.features,
      });

      await waitFor(() => {
        expect(fetchMock.callHistory.called("path:/api/database/1")).toBe(true);
      });
      await userEvent.hover(screen.getByTestId("run-button"));

      expect(
        await screen.findByRole("tooltip", { name: testCase.reason }),
      ).toBeInTheDocument();
    },
  );

  it("gives no reason in a worktree when the database is set up", async () => {
    setup({
      currentUser: WORKTREE_USER,
      transform: DISABLED_TRANSFORM,
      databaseSettings: {
        "database-transform-table-remapping-enabled": true,
        "database-transform-table-remapping-schema": "mb_dev",
      },
    });

    await waitFor(() => {
      expect(fetchMock.callHistory.called("path:/api/database/1")).toBe(true);
    });
    await userEvent.hover(screen.getByTestId("run-button"));

    expect(screen.queryByRole("tooltip")).not.toBeInTheDocument();
  });

  it("does not load the database in a worktree when the transform can be run", async () => {
    setup({ currentUser: WORKTREE_USER });

    expect(screen.getByTestId("run-button")).toBeEnabled();
    await userEvent.hover(screen.getByTestId("run-button"));

    expect(screen.queryByRole("tooltip")).not.toBeInTheDocument();
    expect(fetchMock.callHistory.called("path:/api/database/1")).toBe(false);
  });

  it("loads content again after a run in a worktree, which can replace ids in it", async () => {
    const { loadCard } = setup({ currentUser: WORKTREE_USER });
    await loadCard();
    expect(getCardCalls()).toHaveLength(1);

    await userEvent.click(screen.getByTestId("run-button"));

    await waitFor(() => {
      expect(getCardCalls()).toHaveLength(2);
    });
  });

  it("does not load content again after a run in the main app", async () => {
    const { loadCard } = setup();
    await loadCard();

    await userEvent.click(screen.getByTestId("run-button"));

    await waitFor(() => {
      expect(
        fetchMock.callHistory.called(`path:/api/transform/${TRANSFORM_ID}/run`),
      ).toBe(true);
    });
    expect(getCardCalls()).toHaveLength(1);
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

  it("loads content again when a DAG run in a worktree is done", async () => {
    const { loadCard } = setup({
      currentUser: WORKTREE_USER,
      dagMembers: [
        createMockTransformRunForJobRun({ id: 1, status: "succeeded" }),
      ],
    });
    await loadCard();

    await triggerUpstreamRun();

    await waitFor(() => {
      expect(getCardCalls()).toHaveLength(2);
    });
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
