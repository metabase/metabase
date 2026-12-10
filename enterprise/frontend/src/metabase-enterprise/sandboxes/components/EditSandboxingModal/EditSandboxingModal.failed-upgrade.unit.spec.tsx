import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupAdhocQueryEndpoint,
  setupAdhocQueryMetadataEndpoint,
  setupCollectionsEndpoints,
  setupCopySandboxQuestionsEndpoint,
  setupDatabasesEndpoints,
  setupNativeQuerySnippetEndpoints,
  setupRecentViewsAndSelectionsEndpoints,
  setupSandboxUpgradeFailureEndpoint,
  setupValidateSandboxEndpoint,
} from "__support__/server-mocks";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  waitForLoaderToBeRemoved,
  within,
} from "__support__/ui";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import type { SandboxDraft } from "metabase-enterprise/sandboxes/types";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type {
  GroupTableAccessPolicy,
  SandboxUpgradeFailure,
} from "metabase-types/api";
import {
  createMockCardQueryMetadata,
  createMockCollection,
  createMockDataset,
  createMockGroup,
  createMockGroupTableAccessPolicy,
  createMockSandboxQuestion,
  createMockSandboxUpgradeFailure,
} from "metabase-types/api/mocks";
import {
  PEOPLE,
  PEOPLE_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import EditSandboxingModal from "./EditSandboxingModal";

const SOURCE_QUESTION = { id: 7, name: "People in my state" };

const FAILURE: SandboxUpgradeFailure = {
  ...createMockSandboxUpgradeFailure({
    message: "The snippet of {{snippet: gone}} does not exist.",
    source_question: SOURCE_QUESTION,
  }),
  reason: "missing-snippet",
  tag_name: "snippet: gone",
};

const REMAPPINGS: GroupTableAccessPolicy["attribute_remappings"] = {
  foo: ["dimension", ["field", PEOPLE.STATE, null], { "stage-number": 0 }],
};

const FAILED_POLICY = createMockGroupTableAccessPolicy({
  id: 3,
  table_id: PEOPLE_ID,
  group_id: 1,
  permission_id: 50,
  attribute_remappings: REMAPPINGS,
  questions: [],
  upgrade_failure: { reason: "missing-snippet" },
});

const PEOPLE_QUERY = Lib.toJsQuery(
  Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [{ source: { type: "table", id: PEOPLE_ID } }],
  }),
);

const COPY = createMockSandboxQuestion({
  id: 20,
  name: SOURCE_QUESTION.name,
  source_question_id: SOURCE_QUESTION.id,
  query: PEOPLE_QUERY,
});

interface SetupOpts {
  policy?: GroupTableAccessPolicy;
  draft?: SandboxDraft;
  failure?: SandboxUpgradeFailure;
  failureError?: string;
  copyError?: string;
}

const setup = async ({
  policy = FAILED_POLICY,
  draft,
  failure = FAILURE,
  failureError,
  copyError,
}: SetupOpts = {}) => {
  mockGetBoundingClientRect();
  const database = createSampleDatabase();
  const rootCollection = createMockCollection({
    ...ROOT_COLLECTION,
    can_write: true,
  });

  setupDatabasesEndpoints([database]);
  setupCollectionsEndpoints({ collections: [rootCollection], rootCollection });
  setupRecentViewsAndSelectionsEndpoints([]);
  setupNativeQuerySnippetEndpoints();
  setupAdhocQueryEndpoint(createMockDataset());
  setupAdhocQueryMetadataEndpoint(
    createMockCardQueryMetadata({ databases: [database] }),
  );
  if (failureError != null) {
    fetchMock.get(`path:/api/mt/gtap/${policy.id}/failure`, {
      status: 500,
      body: { message: failureError },
    });
  } else {
    setupSandboxUpgradeFailureEndpoint(policy.id, failure);
  }
  setupValidateSandboxEndpoint();
  if (copyError != null) {
    fetchMock.post("path:/api/mt/gtap/copy", {
      status: 400,
      body: { message: copyError },
    });
  } else {
    setupCopySandboxQuestionsEndpoint({
      questions: [COPY],
      copy_ids: { [SOURCE_QUESTION.id]: COPY.id },
    });
  }
  fetchMock.get(
    "path:/api/permissions/group/1",
    createMockGroup({ members: [] }),
  );

  const onSave = jest.fn<void, [SandboxDraft]>();

  renderWithProviders(
    <EditSandboxingModal
      onCancel={jest.fn<void, []>()}
      onSave={onSave}
      attributes={["foo", "bar"]}
      params={{ groupId: 1, tableId: PEOPLE_ID }}
      policy={policy}
      draft={draft}
    />,
  );

  await waitForLoaderToBeRemoved();

  return { onSave };
};

const getCopyBodies = () =>
  fetchMock.callHistory
    .calls("path:/api/mt/gtap/copy")
    .map((call): unknown => JSON.parse(String(call.options.body)));

const save = async () => {
  await userEvent.click(await screen.findByRole("button", { name: "Save" }));
  await waitFor(() =>
    expect(screen.getByRole("button", { name: "Save" })).toBeEnabled(),
  );
};

const getSavedDraft = (onSave: jest.Mock<void, [SandboxDraft]>) => {
  expect(onSave).toHaveBeenCalledTimes(1);
  return onSave.mock.calls[0][0];
};

registerVisualizations();

describe("EditSandboxingModal for a sandbox that failed the upgrade", () => {
  it("should show the stored reason, and refuse to save before a repair", async () => {
    await setup();

    expect(
      await screen.findByText(
        "The question was “People in my state”. The question’s SQL uses {{snippet: gone}}, and that snippet no longer exists.",
      ),
    ).toBeInTheDocument();
    expect(
      screen.getByText(
        "Error details: The snippet of {{snippet: gone}} does not exist.",
      ),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("radio", {
        name: "Use a query to create a custom view for this table",
      }),
    ).toBeChecked();
    expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
  });

  it("should show an error when the reason of the failure cannot be loaded", async () => {
    await setup({ failureError: "The failure could not be read." });

    expect(
      await screen.findByText("This sandbox needs a query"),
    ).toBeInTheDocument();
    await waitFor(() =>
      expect(
        fetchMock.callHistory.calls(
          `path:/api/mt/gtap/${FAILED_POLICY.id}/failure`,
        ),
      ).toHaveLength(1),
    );
    expect(
      await screen.findByText("The failure could not be read."),
    ).toBeInTheDocument();
  });

  it("should not show the alert for an attribute-only sandbox", async () => {
    await setup({
      policy: { ...FAILED_POLICY, upgrade_failure: null },
    });

    expect(
      screen.queryByText("This sandbox needs a query"),
    ).not.toBeInTheDocument();
    expect(
      fetchMock.callHistory.calls(
        `path:/api/mt/gtap/${FAILED_POLICY.id}/failure`,
      ),
    ).toHaveLength(0);
  });

  it("should repair by copying the question the sandbox used again, keeping the remappings", async () => {
    const { onSave } = await setup();

    await userEvent.click(
      await screen.findByRole("button", {
        name: "Copy “People in my state” again",
      }),
    );
    expect(
      await screen.findByTestId("sandbox-query-preview"),
    ).toBeInTheDocument();
    expect(
      screen.queryByText("This sandbox needs a query"),
    ).not.toBeInTheDocument();
    await save();

    expect(getCopyBodies()).toEqual([{ card_ids: [SOURCE_QUESTION.id] }]);
    expect(getSavedDraft(onSave)).toEqual({
      write: {
        id: FAILED_POLICY.id,
        group_id: 1,
        table_id: PEOPLE_ID,
        attribute_remappings: REMAPPINGS,
        query: COPY.query,
        source_question_id: SOURCE_QUESTION.id,
      },
      questions: [],
    });
  });

  it("should stage the copied query when the question is copied again while the column filter is chosen", async () => {
    const { onSave } = await setup();

    await userEvent.click(
      screen.getByRole("radio", { name: "Filter by a column in the table" }),
    );
    await userEvent.click(
      await screen.findByRole("button", {
        name: "Copy “People in my state” again",
      }),
    );
    await waitFor(() => expect(getCopyBodies()).toHaveLength(1));
    await save();

    expect(getSavedDraft(onSave).write).toMatchObject({
      id: FAILED_POLICY.id,
      query: COPY.query,
      source_question_id: SOURCE_QUESTION.id,
    });
  });

  it("should show the error of a failed copy while the column filter is chosen", async () => {
    await setup({ copyError: "Question 7 cannot be copied." });

    await userEvent.click(
      screen.getByRole("radio", { name: "Filter by a column in the table" }),
    );
    await userEvent.click(
      await screen.findByRole("button", {
        name: "Copy “People in my state” again",
      }),
    );
    await waitFor(() => expect(getCopyBodies()).toHaveLength(1));

    expect(
      await screen.findByText("Question 7 cannot be copied."),
    ).toBeInTheDocument();
  });

  it("should repair by writing a new query", async () => {
    const { onSave } = await setup({
      failure: { ...FAILURE, source_question: null },
    });

    expect(
      await screen.findByText(
        "To repair this sandbox, write a new query with “New query”, or choose “Filter by a column in the table”.",
      ),
    ).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: /New query/ }));
    await userEvent.click(
      await screen.findByRole("menuitem", { name: /Use a native query/ }),
    );
    const editor = await screen.findByRole("dialog", { name: "Sandbox query" });
    await userEvent.type(
      within(within(editor).getByTestId("mock-native-query-editor")).getByRole(
        "textbox",
      ),
      "SELECT * FROM PEOPLE",
    );
    await userEvent.click(screen.getByRole("button", { name: "Done" }));
    await waitFor(() =>
      expect(
        screen.queryByRole("dialog", { name: "Sandbox query" }),
      ).not.toBeInTheDocument(),
    );
    expect(
      screen.queryByText("This sandbox needs a query"),
    ).not.toBeInTheDocument();
    await save();

    const draft = getSavedDraft(onSave);
    expect(draft.write).toMatchObject({
      id: FAILED_POLICY.id,
      source_question_id: null,
    });
    expect(
      Lib.rawNativeQuery(
        Lib.fromJsQuery(SAMPLE_PROVIDER, checkNotNull(draft.write.query)),
      ),
    ).toBe("SELECT * FROM PEOPLE");
    expect(getCopyBodies()).toEqual([]);
  });

  it("should send a null query when the sandbox becomes a column filter, so that the failure is cleared", async () => {
    const { onSave } = await setup();

    await userEvent.click(
      await screen.findByText("Filter by a column in the table"),
    );
    await save();

    expect(getSavedDraft(onSave).write).toEqual({
      id: FAILED_POLICY.id,
      group_id: 1,
      table_id: PEOPLE_ID,
      attribute_remappings: REMAPPINGS,
      query: null,
    });
  });

  it("should not show the alert once the page's draft holds a repair", async () => {
    await setup({
      draft: {
        write: {
          id: FAILED_POLICY.id,
          group_id: 1,
          table_id: PEOPLE_ID,
          attribute_remappings: REMAPPINGS,
          query: PEOPLE_QUERY,
          source_question_id: SOURCE_QUESTION.id,
        },
        questions: [],
      },
    });

    expect(
      await screen.findByTestId("sandbox-query-preview"),
    ).toBeInTheDocument();
    expect(
      screen.queryByText("This sandbox needs a query"),
    ).not.toBeInTheDocument();
  });
});
