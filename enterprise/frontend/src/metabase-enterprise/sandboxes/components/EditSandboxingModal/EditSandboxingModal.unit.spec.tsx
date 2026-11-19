import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupAdhocQueryMetadataEndpoint,
  setupCardQueryMetadataEndpoint,
  setupCardsEndpoints,
  setupCloseGroupTableAccessPolicyEndpoint,
  setupCollectionsEndpoints,
  setupDatabasesEndpoints,
  setupNativeQuerySnippetEndpoints,
  setupRecentViewsAndSelectionsEndpoints,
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
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type {
  CloseGroupTableAccessPolicyResponse,
  Database,
  DatabaseFeature,
  DatasetQuery,
  GroupTableAccessPolicy,
  GroupTableAccessPolicyWrite,
  SandboxConversionFailure,
} from "metabase-types/api";
import {
  COMMON_DATABASE_FEATURES,
  createMockCard,
  createMockCardQueryMetadata,
  createMockCollection,
  createMockDatabase,
  createMockGroup,
  createMockGroupTableAccessPolicy,
  createMockTable,
} from "metabase-types/api/mocks";
import {
  PEOPLE,
  PEOPLE_ID,
  SAMPLE_DB_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import EditSandboxingModal from "./EditSandboxingModal";

const attributes = ["foo", "bar"];
const params = {
  groupId: "1",
  tableId: String(PEOPLE_ID),
};

const EDITABLE_ROOT_COLLECTION = createMockCollection({
  ...ROOT_COLLECTION,
  can_write: true,
});

const TEST_CARD = createMockCard({
  id: 1,
  name: "sandbox question",
  can_write: true,
  collection_id: null,
  database_id: SAMPLE_DB_ID,
  dataset_query: Lib.toJsQuery(
    Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [{ source: { type: "table", id: PEOPLE_ID } }],
    }),
  ),
});

const QUERY_POLICY = createMockGroupTableAccessPolicy({
  id: 1,
  table_id: PEOPLE_ID,
  group_id: 1,
  source_question_id: TEST_CARD.id,
  dataset_query: TEST_CARD.dataset_query,
  conversion_state: "closed",
  permission_id: 50,
  attribute_remappings: {
    foo: ["dimension", ["field", PEOPLE.EMAIL, null], { "stage-number": 0 }],
  },
});

const NATIVE_SQL = "SELECT * FROM PEOPLE WHERE STATE = {{state}}";

const NATIVE_POLICY = createMockGroupTableAccessPolicy({
  id: 1,
  table_id: PEOPLE_ID,
  group_id: 1,
  source_question_id: TEST_CARD.id,
  dataset_query: Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
    query: NATIVE_SQL,
    templateTags: {
      state: {
        id: "state-tag",
        name: "state",
        "display-name": "State",
        type: "text",
      },
    },
  }),
  conversion_state: "closed",
  permission_id: 50,
  attribute_remappings: {
    foo: ["variable", ["template-tag", "state"]],
  },
});

const nativeStageColumn = (name: string, baseType: string) => ({
  "lib/type": "metadata/column",
  name,
  "display-name": name,
  "base-type": baseType,
  "effective-type": baseType,
});

// Lib can't build a native stage with columns
const QUERY_OVER_NATIVE_STAGE = {
  "lib/type": "mbql/query",
  database: SAMPLE_DB_ID,
  stages: [
    {
      "lib/type": "mbql.stage/native",
      native: "SELECT ID, STATE FROM PEOPLE",
      "lib/stage-metadata": {
        "lib/type": "metadata/results",
        columns: [
          nativeStageColumn("ID", "type/BigInteger"),
          nativeStageColumn("STATE", "type/Text"),
        ],
      },
    },
    { "lib/type": "mbql.stage/mbql" },
  ],
} as unknown as DatasetQuery;

const COPIED_NATIVE_SQL =
  "SELECT * FROM (SELECT * FROM PEOPLE) AS p WHERE STATE = 'CA'";

const COPIED_NATIVE_QUERY = Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
  query: COPIED_NATIVE_SQL,
});

const OTHER_DATABASE_CARD = createMockCard({
  id: 2,
  name: "other database question",
  collection_id: null,
  database_id: SAMPLE_DB_ID + 1,
});

const OTHER_DATABASE = createMockDatabase({
  id: SAMPLE_DB_ID + 1,
  name: "Other database",
  tables: [
    createMockTable({
      id: 1001,
      db_id: SAMPLE_DB_ID + 1,
      name: "ACCOUNTS",
      display_name: "Accounts",
    }),
  ],
});

const ATTRIBUTE_ONLY_POLICY = createMockGroupTableAccessPolicy({
  id: 1,
  table_id: PEOPLE_ID,
  group_id: 1,
  conversion_state: "closed",
  permission_id: 50,
  attribute_remappings: {
    foo: ["dimension", ["field", 13, null]],
  },
});

const FAILED_POLICY = createMockGroupTableAccessPolicy({
  id: 1,
  table_id: PEOPLE_ID,
  group_id: 1,
  source_question_id: TEST_CARD.id,
  dataset_query: null,
  conversion_state: "failed",
  permission_id: 50,
  attribute_remappings: NATIVE_POLICY.attribute_remappings,
});

const OLD_QUESTION = {
  id: TEST_CARD.id,
  name: "Customers by state",
  dataset_query: checkNotNull(NATIVE_POLICY.dataset_query),
};

const FAILURE_LEAD =
  "Sandboxes now hold their own queries, rather than using a card's query. An error occurred during query conversion for this sandbox.";

interface SetupOpts {
  shouldMockQuestions?: boolean;
  policy?: GroupTableAccessPolicy;
  draft?: GroupTableAccessPolicyWrite;
  features?: DatabaseFeature[];
  validationError?: string;
  compiledSql?: string;
  compileError?: string;
  closeResponse?: CloseGroupTableAccessPolicyResponse;
  otherDatabases?: Database[];
  failure?: SandboxConversionFailure;
}

const setup = async ({
  shouldMockQuestions = false,
  policy = undefined,
  draft = undefined,
  features = COMMON_DATABASE_FEATURES,
  validationError,
  compiledSql = "",
  compileError,
  closeResponse = { status: "closed", dataset_query: COPIED_NATIVE_QUERY },
  otherDatabases = [],
  failure,
}: SetupOpts = {}) => {
  mockGetBoundingClientRect();
  const database = createSampleDatabase({ features: features });

  setupDatabasesEndpoints([database, ...otherDatabases]);
  setupCollectionsEndpoints({
    collections: [EDITABLE_ROOT_COLLECTION],
    rootCollection: EDITABLE_ROOT_COLLECTION,
  });

  setupRecentViewsAndSelectionsEndpoints([]);
  setupNativeQuerySnippetEndpoints();
  setupAdhocQueryMetadataEndpoint(
    createMockCardQueryMetadata({ databases: [database] }),
  );

  fetchMock.post(
    "path:/api/mt/gtap/validate",
    validationError != null
      ? { status: 400, body: { message: validationError } }
      : 204,
  );
  setupCloseGroupTableAccessPolicyEndpoint(closeResponse);
  fetchMock.post(
    "path:/api/dataset/native",
    compileError != null
      ? { status: 400, body: { message: compileError } }
      : { query: compiledSql, params: null },
  );
  fetchMock.get(
    "path:/api/permissions/group/1",
    createMockGroup({ name: "Sales", members: [] }),
  );
  if (failure != null) {
    fetchMock.get("path:/api/mt/gtap/1/failure", { body: failure });
  }

  if (shouldMockQuestions) {
    fetchMock.get("path:/api/collection/root/items", {
      data: [TEST_CARD, OTHER_DATABASE_CARD].map((card) => ({
        id: card.id,
        name: card.name,
        model: "card",
        database_id: card.database_id,
      })),
    });
    fetchMock.get("path:/api/collection/1/items", {
      data: [],
    });
    fetchMock.get("path:/api/collection/1", EDITABLE_ROOT_COLLECTION);
    setupCardsEndpoints([TEST_CARD]);
    setupCardQueryMetadataEndpoint(
      TEST_CARD,
      createMockCardQueryMetadata({
        databases: [database],
      }),
    );
  }

  const onSave = jest.fn<void, [GroupTableAccessPolicyWrite]>();

  renderWithProviders(
    <EditSandboxingModal
      onCancel={jest.fn()}
      onSave={onSave}
      attributes={attributes}
      params={params}
      policy={policy}
      draft={draft}
    />,
  );

  await waitForLoaderToBeRemoved();

  return { onSave };
};

const openCopyPicker = async () => {
  await userEvent.click(
    await screen.findByRole("button", { name: /New query/ }),
  );
  await userEvent.click(
    await screen.findByRole("menuitem", {
      name: /Copy a query from an existing question/,
    }),
  );
  return await screen.findByTestId("entity-picker-modal");
};

const copyTestCard = async () => {
  const picker = await openCopyPicker();
  await userEvent.click(
    await within(picker).findByRole("link", { name: /sandbox question/i }),
  );
  await userEvent.click(
    await within(picker).findByRole("button", { name: "Copy query" }),
  );
  await waitFor(() =>
    expect(screen.queryByTestId("entity-picker-modal")).not.toBeInTheDocument(),
  );
};

const getCloseBodies = () =>
  fetchMock.callHistory
    .calls("path:/api/mt/gtap/close")
    .map((call): unknown => JSON.parse(String(call.options.body)));

const save = async () => {
  await userEvent.click(await screen.findByText("Save"));
  await waitFor(() => {
    expect(screen.queryByText("Saving...")).not.toBeInTheDocument();
  });
};

const editQuery = async () => {
  await userEvent.click(
    await screen.findByRole("button", { name: /Edit query/ }),
  );
  return await screen.findByRole("dialog", { name: "Sandbox query" });
};

const addRowLimit = async (editor: HTMLElement) => {
  await userEvent.click(
    await within(editor).findByRole("button", { name: "Row limit" }),
  );
  await userEvent.type(
    await within(editor).findByPlaceholderText("Enter a limit"),
    "10",
  );
  await userEvent.tab();
};

const done = async () => {
  await userEvent.click(screen.getByRole("button", { name: "Done" }));
};

const getCompileBodies = () =>
  fetchMock.callHistory
    .calls("path:/api/dataset/native")
    .map((call): unknown => JSON.parse(String(call.options.body)));

const getValidateBodies = () =>
  fetchMock.callHistory
    .calls("path:/api/mt/gtap/validate")
    .map((call): unknown => JSON.parse(String(call.options.body)));

const startNewQuery = async (entry: string) => {
  await userEvent.click(
    await screen.findByRole("button", { name: /New query/ }),
  );
  await userEvent.click(
    await screen.findByRole("menuitem", { name: new RegExp(entry) }),
  );
  return await screen.findByRole("dialog", { name: "Sandbox query" });
};

const useSandboxQueryMode = async () => {
  await userEvent.click(
    await screen.findByText(
      "Use a saved question to create a custom view for this table",
    ),
  );
};

const getSqlTextbox = (editor: HTMLElement) =>
  within(within(editor).getByTestId("mock-native-query-editor")).getByRole(
    "textbox",
  );

const typeSql = async (editor: HTMLElement, sql: string) => {
  await userEvent.type(getSqlTextbox(editor), sql);
};

const convertToSql = async (editor: HTMLElement) => {
  await userEvent.click(
    within(editor).getByRole("button", { name: "View SQL" }),
  );
  await userEvent.click(
    await within(editor).findByRole("button", {
      name: "Convert this question to SQL",
    }),
  );
  await waitFor(() =>
    expect(
      within(editor).getByTestId("mock-native-query-editor"),
    ).toBeInTheDocument(),
  );
};

const MISSING_TARGET_REASON =
  "Each attribute remapping needs a target. Pick one, or remove the remapping.";

const getStagedQuery = (write: GroupTableAccessPolicyWrite) =>
  Lib.fromJsQuery(SAMPLE_PROVIDER, checkNotNull(write.dataset_query));

describe("EditSandboxingModal", () => {
  afterEach(() => {
    jest.clearAllMocks();
  });

  describe("creating new policy", () => {
    it("should save a column filter as an attribute-only sandbox", async () => {
      const { onSave } = await setup();

      expect(
        screen.getByText("Filter by a column in the table"),
      ).toBeInTheDocument();

      expect(
        await screen.findByText(
          "Use a saved question to create a custom view for this table",
        ),
      ).toBeInTheDocument();

      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();

      await userEvent.click(await screen.findByText("Pick a column"));
      await userEvent.click(await screen.findByText("ID"));

      await userEvent.click(
        screen.getByPlaceholderText("Pick a user attribute"),
      );
      await userEvent.click(await screen.findByText("foo"));

      await save();

      expect(onSave).toHaveBeenCalledTimes(1);
      expect(onSave).toHaveBeenCalledWith({
        attribute_remappings: {
          foo: [
            "dimension",
            ["field", PEOPLE.ID, { "base-type": "type/BigInteger" }],
            { "stage-number": 0 },
          ],
        },
        dataset_query: null,
        group_id: 1,
        table_id: PEOPLE_ID,
      });
      expect(getValidateBodies()).toEqual([]);
    });

    it("should not allow sandboxing with a question if that feature is not enabled", async () => {
      const { onSave } = await setup({ features: [] });

      expect(
        screen.queryByText("Filter by a column in the table"),
      ).not.toBeInTheDocument();

      expect(
        screen.queryByText(
          "Use a saved question to create a custom view for this table",
        ),
      ).not.toBeInTheDocument();

      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();

      await userEvent.click(await screen.findByText("Pick a column"));
      await userEvent.click(await screen.findByText("ID"));

      await userEvent.click(
        screen.getByPlaceholderText("Pick a user attribute"),
      );
      await userEvent.click(await screen.findByText("foo"));

      await save();

      expect(onSave).toHaveBeenCalledWith({
        attribute_remappings: {
          foo: [
            "dimension",
            ["field", PEOPLE.ID, { "base-type": "type/BigInteger" }],
            { "stage-number": 0 },
          ],
        },
        dataset_query: null,
        group_id: 1,
        table_id: PEOPLE_ID,
      });
    });
  });

  describe("editing policies", () => {
    it("should show an MBQL sandbox query read-only, with its remappings, and never its source question", async () => {
      await setup({ shouldMockQuestions: true, policy: QUERY_POLICY });

      expect(
        screen.getByRole("radio", {
          name: "Use a saved question to create a custom view for this table",
        }),
      ).toBeChecked();
      expect(
        await screen.findByTestId("sandbox-query-notebook"),
      ).toBeInTheDocument();
      expect(screen.queryByTestId("mapping-editor")).not.toBeInTheDocument();
      expect(screen.getByText("foo")).toBeInTheDocument();
      expect(
        screen.getByText("rows returned by this sandbox's query"),
      ).toBeInTheDocument();
      expect(screen.queryByText(/sandbox question/)).not.toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
    });

    it("should name a column target in the read-only remappings on a cold open", async () => {
      await setup({ policy: QUERY_POLICY });

      expect(await screen.findByText("Email")).toBeInTheDocument();
      expect(screen.getByLabelText("Summary")).toHaveTextContent(
        "where Email field equals foo",
      );
    });

    it("should unset a remapping whose variable is removed, and refuse Done until it has a target", async () => {
      const { onSave } = await setup({ policy: NATIVE_POLICY });

      const editor = await editQuery();
      expect(await within(editor).findByText("State")).toBeInTheDocument();
      await userEvent.clear(getSqlTextbox(editor));
      await typeSql(editor, "SELECT * FROM PEOPLE");
      expect(
        await within(editor).findByText("Pick a parameter"),
      ).toBeInTheDocument();
      await done();

      expect(
        await within(editor).findByText(MISSING_TARGET_REASON),
      ).toBeInTheDocument();
      expect(onSave).not.toHaveBeenCalled();
      expect(getValidateBodies()).toEqual([]);

      await userEvent.click(within(editor).getByLabelText("Remove mapping"));
      await done();

      await waitFor(() => expect(onSave).toHaveBeenCalledTimes(1));
      expect(onSave.mock.calls[0][0].attribute_remappings).toEqual({});
    });

    it("should keep a remapping whose variable is still in the edited query", async () => {
      const { onSave } = await setup({ policy: NATIVE_POLICY });

      const editor = await editQuery();
      await typeSql(editor, " LIMIT 10");
      await done();

      await waitFor(() => expect(onSave).toHaveBeenCalledTimes(1));
      const [write] = onSave.mock.calls[0];
      expect(write.attribute_remappings).toEqual(
        NATIVE_POLICY.attribute_remappings,
      );
      expect(Lib.rawNativeQuery(getStagedQuery(write))).toBe(
        `${NATIVE_SQL} LIMIT 10`,
      );
    });

    it("should unset a column remapping when the query is converted to SQL", async () => {
      const { onSave } = await setup({
        policy: QUERY_POLICY,
        compiledSql: "SELECT * FROM PEOPLE",
      });

      const editor = await editQuery();
      expect(await within(editor).findByText("Email")).toBeInTheDocument();
      await convertToSql(editor);

      expect(
        await within(editor).findByText("Pick a parameter"),
      ).toBeInTheDocument();
      await done();
      expect(
        await within(editor).findByText(MISSING_TARGET_REASON),
      ).toBeInTheDocument();
      expect(onSave).not.toHaveBeenCalled();
    });

    it("should show a native sandbox query read-only as SQL, with its remappings", async () => {
      await setup({ policy: NATIVE_POLICY });

      expect(screen.getByTestId("sandbox-query-sql")).toHaveTextContent(
        NATIVE_SQL,
      );
      expect(screen.getByLabelText("Summary")).toHaveTextContent(
        "where state variable equals foo",
      );
      expect(screen.queryByTestId("mapping-editor")).not.toBeInTheDocument();
    });

    it("should edit the remappings beside the query and leave the stored query untouched", async () => {
      const { onSave } = await setup({
        policy: createMockGroupTableAccessPolicy({
          ...QUERY_POLICY,
          source_question_id: null,
        }),
      });

      const editor = await editQuery();
      expect(within(editor).getByTestId("mapping-editor")).toBeInTheDocument();
      await userEvent.click(within(editor).getByLabelText("Remove mapping"));
      await done();

      await waitFor(() => expect(onSave).toHaveBeenCalledTimes(1));
      expect(getValidateBodies()).toEqual([]);
      expect(onSave).toHaveBeenCalledWith({
        id: 1,
        attribute_remappings: {},
        group_id: 1,
        table_id: PEOPLE_ID,
      });
    });

    it("should validate and stage an edited query in the query form", async () => {
      const { onSave } = await setup({ policy: QUERY_POLICY });

      const editor = await editQuery();
      await addRowLimit(editor);
      await done();

      await waitFor(() => expect(onSave).toHaveBeenCalledTimes(1));
      const [write] = onSave.mock.calls[0];
      expect(write).toMatchObject({
        id: 1,
        group_id: 1,
        table_id: PEOPLE_ID,
        attribute_remappings: QUERY_POLICY.attribute_remappings,
      });
      expect(write.dataset_query).toBeDefined();
      expect(write.source_question_id).toBeUndefined();
      expect(getValidateBodies()).toEqual([
        { table_id: PEOPLE_ID, dataset_query: write.dataset_query },
      ]);
    });

    it("should not offer a table or question on another database as the notebook's data source", async () => {
      await setup({
        policy: QUERY_POLICY,
        otherDatabases: [OTHER_DATABASE],
        shouldMockQuestions: true,
      });

      const editor = await editQuery();
      const dataStep = await within(editor).findByTestId("step-data-0-0");
      await userEvent.click(await within(dataStep).findByText("People"));
      const miniPicker = await screen.findByTestId("mini-picker");
      await userEvent.click(
        await within(miniPicker).findByText("Sample Database"),
      );
      const ourAnalytics = await within(miniPicker).findByText("Our analytics");
      expect(
        within(miniPicker).queryByText("Other database"),
      ).not.toBeInTheDocument();

      await userEvent.click(ourAnalytics);
      expect(
        await within(miniPicker).findByText("sandbox question"),
      ).toBeInTheDocument();
      expect(
        within(miniPicker).queryByText("other database question"),
      ).not.toBeInTheDocument();
    });

    it("should show a query over a native stage as compiled SQL, and not offer to edit it", async () => {
      await setup({
        policy: createMockGroupTableAccessPolicy({
          ...QUERY_POLICY,
          dataset_query: QUERY_OVER_NATIVE_STAGE,
        }),
        compiledSql: "SELECT * FROM (SELECT ID, STATE FROM PEOPLE)",
      });

      expect(
        await screen.findByTestId("sandbox-query-compiled-sql"),
      ).toHaveTextContent("SELECT * FROM (SELECT ID, STATE FROM PEOPLE)");
      expect(screen.getByRole("button", { name: /Edit query/ })).toBeDisabled();
      expect(
        screen.getByText(
          "This query builds on a native query, so it can’t be edited. Replace it with a new query instead.",
        ),
      ).toBeInTheDocument();
      expect(
        screen.queryByTestId("sandbox-query-notebook"),
      ).not.toBeInTheDocument();
      expect(getCompileBodies()).toMatchObject([
        {
          stages: [
            {
              "lib/stage-metadata": {
                columns: [{ name: "ID" }, { name: "STATE" }],
              },
            },
            { "lib/type": "mbql.stage/mbql" },
          ],
        },
      ]);
    });

    it("should show why a query over a native stage cannot be compiled", async () => {
      await setup({
        policy: createMockGroupTableAccessPolicy({
          ...QUERY_POLICY,
          dataset_query: QUERY_OVER_NATIVE_STAGE,
        }),
        compileError: "Table PEOPLE not found",
      });

      expect(
        await screen.findByText("Table PEOPLE not found"),
      ).toBeInTheDocument();
      expect(screen.getByRole("button", { name: /Edit query/ })).toBeDisabled();
    });

    it("should keep the editor open and stage nothing when the query is refused", async () => {
      const { onSave } = await setup({
        policy: QUERY_POLICY,
        validationError: "Cannot close the query",
      });

      const editor = await editQuery();
      await addRowLimit(editor);
      await done();

      expect(
        await within(editor).findByText("Cannot close the query"),
      ).toBeInTheDocument();
      expect(onSave).not.toHaveBeenCalled();
    });

    it("should stage nothing when the editor is cancelled", async () => {
      const { onSave } = await setup({ policy: QUERY_POLICY });

      const editor = await editQuery();
      await userEvent.click(
        within(editor).getByRole("button", { name: "Cancel" }),
      );

      await waitFor(() =>
        expect(
          screen.queryByRole("dialog", { name: "Sandbox query" }),
        ).not.toBeInTheDocument(),
      );
      expect(screen.getByTestId("sandbox-query-notebook")).toBeInTheDocument();
      expect(onSave).not.toHaveBeenCalled();
    });

    it("should keep a staged query when reopened from an unsaved draft", async () => {
      const { onSave } = await setup({
        policy: ATTRIBUTE_ONLY_POLICY,
        draft: {
          id: 1,
          table_id: PEOPLE_ID,
          group_id: 1,
          dataset_query: NATIVE_POLICY.dataset_query,
          attribute_remappings: {},
        },
      });

      expect(screen.getByTestId("sandbox-query-sql")).toHaveTextContent(
        NATIVE_SQL,
      );
      await editQuery();
      await done();

      await waitFor(() => expect(onSave).toHaveBeenCalledTimes(1));
      expect(onSave).toHaveBeenCalledWith({
        id: 1,
        attribute_remappings: {},
        dataset_query: NATIVE_POLICY.dataset_query,
        group_id: 1,
        table_id: PEOPLE_ID,
      });
    });

    it("should send neither policy form when an attribute-only sandbox's mappings change", async () => {
      const { onSave } = await setup({
        policy: createMockGroupTableAccessPolicy({
          ...ATTRIBUTE_ONLY_POLICY,
          conversion_state: null,
          attribute_remappings: {
            foo: ["dimension", ["field", 13, null]],
            bar: ["dimension", ["field", 14, null]],
          },
        }),
      });

      await userEvent.click(screen.getAllByLabelText("Remove mapping")[1]);
      await save();

      expect(onSave).toHaveBeenCalledWith({
        id: 1,
        attribute_remappings: {
          foo: ["dimension", ["field", 13, null]],
        },
        group_id: 1,
        table_id: PEOPLE_ID,
      });
    });

    it("should send the explicit empty query when switching to a column filter", async () => {
      const { onSave } = await setup({
        shouldMockQuestions: true,
        policy: QUERY_POLICY,
      });

      await userEvent.click(
        screen.getByText("Filter by a column in the table"),
      );
      await save();

      expect(getValidateBodies()).toEqual([]);
      expect(onSave).toHaveBeenCalledWith({
        id: 1,
        attribute_remappings: QUERY_POLICY.attribute_remappings,
        dataset_query: null,
        group_id: 1,
        table_id: PEOPLE_ID,
      });
    });
  });
  describe("new query", () => {
    it("should open a menu with the ways to start a query, without a chevron", async () => {
      await setup({ policy: QUERY_POLICY });

      const button = screen.getByRole("button", { name: /New query/ });
      expect(
        within(button).queryByLabelText("chevrondown icon"),
      ).not.toBeInTheDocument();
      await userEvent.click(button);

      expect(
        (await screen.findAllByRole("menuitem")).map(
          (item) => item.textContent,
        ),
      ).toEqual([
        "Use the notebook editor",
        "Use a native query",
        "Copy a query from an existing question",
      ]);
    });

    it("should stage a new notebook query on the sandboxed table, without remappings", async () => {
      const { onSave } = await setup({ policy: QUERY_POLICY });

      const editor = await startNewQuery("Use the notebook editor");
      const dataStep = await within(editor).findByTestId("step-data-0-0");
      expect(await within(dataStep).findByText("People")).toBeInTheDocument();
      expect(within(editor).queryByText("foo")).not.toBeInTheDocument();
      await done();

      await waitFor(() => expect(onSave).toHaveBeenCalledTimes(1));
      const [write] = onSave.mock.calls[0];
      expect(write).toMatchObject({
        id: 1,
        group_id: 1,
        table_id: PEOPLE_ID,
        attribute_remappings: {},
      });
      expect(write.source_question_id).toBeUndefined();
      const query = getStagedQuery(write);
      expect(Lib.databaseID(query)).toBe(SAMPLE_DB_ID);
      expect(Lib.queryDisplayInfo(query).isNative).toBe(false);
      expect(Lib.primarySourceTableId(query)).toBe(PEOPLE_ID);
      expect(getValidateBodies()).toEqual([
        { table_id: PEOPLE_ID, dataset_query: write.dataset_query },
      ]);
    });

    it("should stage a new native query, without remappings", async () => {
      const { onSave } = await setup({ policy: NATIVE_POLICY });

      const editor = await startNewQuery("Use a native query");
      expect(getSqlTextbox(editor)).toHaveValue("");
      await typeSql(editor, "SELECT * FROM PEOPLE");
      await done();

      await waitFor(() => expect(onSave).toHaveBeenCalledTimes(1));
      const [write] = onSave.mock.calls[0];
      expect(write).toMatchObject({ id: 1, attribute_remappings: {} });
      const query = getStagedQuery(write);
      expect(Lib.databaseID(query)).toBe(SAMPLE_DB_ID);
      expect(Lib.rawNativeQuery(query)).toBe("SELECT * FROM PEOPLE");
    });

    it("should not offer to switch a native query to another database", async () => {
      await setup({ policy: NATIVE_POLICY, otherDatabases: [OTHER_DATABASE] });

      const editor = await startNewQuery("Use a native query");
      expect(getSqlTextbox(editor)).toBeInTheDocument();
      expect(
        within(editor).queryByText("Sample Database"),
      ).not.toBeInTheDocument();
    });

    it("should leave the query and its remappings untouched when the editor is cancelled", async () => {
      const { onSave } = await setup({ policy: QUERY_POLICY });

      const editor = await startNewQuery("Use a native query");
      await typeSql(editor, "SELECT 1");
      await userEvent.click(
        within(editor).getByRole("button", { name: "Cancel" }),
      );

      await waitFor(() =>
        expect(
          screen.queryByRole("dialog", { name: "Sandbox query" }),
        ).not.toBeInTheDocument(),
      );
      expect(screen.getByTestId("sandbox-query-notebook")).toBeInTheDocument();
      expect(screen.getByText("foo")).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();

      const reopened = await editQuery();
      expect(
        within(reopened).getByTestId("mapping-editor"),
      ).toBeInTheDocument();
      expect(onSave).not.toHaveBeenCalled();
    });

    it("should give a filter-by-column sandbox a query", async () => {
      const { onSave } = await setup({ policy: ATTRIBUTE_ONLY_POLICY });

      await useSandboxQueryMode();
      const editor = await startNewQuery("Use a native query");
      await typeSql(editor, "SELECT * FROM PEOPLE");
      await done();

      await waitFor(() => expect(onSave).toHaveBeenCalledTimes(1));
      const [write] = onSave.mock.calls[0];
      expect(write).toMatchObject({
        id: 1,
        group_id: 1,
        table_id: PEOPLE_ID,
        attribute_remappings: {},
      });
      expect(Lib.rawNativeQuery(getStagedQuery(write))).toBe(
        "SELECT * FROM PEOPLE",
      );
    });

    it("should create a sandbox with a query on a table that had none", async () => {
      const { onSave } = await setup();

      await useSandboxQueryMode();
      const editor = await startNewQuery("Use a native query");
      await typeSql(editor, "SELECT * FROM PEOPLE");
      await done();

      await waitFor(() => expect(onSave).toHaveBeenCalledTimes(1));
      const [write] = onSave.mock.calls[0];
      expect(write.id).toBeUndefined();
      expect(write).toMatchObject({
        group_id: 1,
        table_id: PEOPLE_ID,
        attribute_remappings: {},
      });
      expect(write.dataset_query).toBeDefined();
    });
  });
  describe("copy a query from a question", () => {
    it("should open the question picker with the copy title and confirm label, offering the table's database only", async () => {
      await setup({ shouldMockQuestions: true, policy: QUERY_POLICY });

      const picker = await openCopyPicker();
      expect(
        await within(picker).findByText("Copy a query from a question"),
      ).toBeInTheDocument();
      expect(
        await within(picker).findByRole("link", { name: /sandbox question/i }),
      ).toBeInTheDocument();
      expect(
        within(picker).queryByText("other database question"),
      ).not.toBeInTheDocument();
      expect(
        within(picker).getByRole("button", { name: "Copy query" }),
      ).toBeInTheDocument();
    });

    it("should stage the closed query of an MBQL question read-only, resetting the remappings", async () => {
      const { onSave } = await setup({
        shouldMockQuestions: true,
        policy: NATIVE_POLICY,
        closeResponse: {
          status: "closed",
          dataset_query: TEST_CARD.dataset_query,
        },
      });

      await copyTestCard();

      expect(getCloseBodies()).toEqual([
        { table_id: PEOPLE_ID, source_question_id: TEST_CARD.id },
      ]);
      expect(
        await screen.findByTestId("sandbox-query-notebook"),
      ).toBeInTheDocument();
      expect(screen.queryByTestId("sandbox-query-sql")).not.toBeInTheDocument();
      expect(screen.queryByText("foo")).not.toBeInTheDocument();
      expect(screen.queryByText(/sandbox question/)).not.toBeInTheDocument();

      await save();

      expect(onSave).toHaveBeenCalledTimes(1);
      expect(onSave).toHaveBeenCalledWith({
        id: 1,
        group_id: 1,
        table_id: PEOPLE_ID,
        attribute_remappings: {},
        dataset_query: TEST_CARD.dataset_query,
        source_question_id: TEST_CARD.id,
      });
      expect(getValidateBodies()).toEqual([]);
    });

    it.each([
      ["a plain native question", "SELECT * FROM PEOPLE"],
      ["a native question with a snippet and a card tag", COPIED_NATIVE_SQL],
    ])("should stage the closed query of %s", async (_description, sql) => {
      const closedQuery = Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
        query: sql,
      });
      const { onSave } = await setup({
        shouldMockQuestions: true,
        policy: QUERY_POLICY,
        closeResponse: { status: "closed", dataset_query: closedQuery },
      });

      await copyTestCard();

      expect(await screen.findByTestId("sandbox-query-sql")).toHaveTextContent(
        sql,
      );
      expect(
        screen.queryByTestId("sandbox-query-notebook"),
      ).not.toBeInTheDocument();

      await save();

      expect(onSave).toHaveBeenCalledWith({
        id: 1,
        group_id: 1,
        table_id: PEOPLE_ID,
        attribute_remappings: {},
        dataset_query: closedQuery,
        source_question_id: TEST_CARD.id,
      });
    });

    it("should send a copied query over a native stage back as closed, with the stage's columns", async () => {
      const { onSave } = await setup({
        shouldMockQuestions: true,
        policy: QUERY_POLICY,
        closeResponse: {
          status: "closed",
          dataset_query: QUERY_OVER_NATIVE_STAGE,
        },
      });

      await copyTestCard();
      expect(
        await screen.findByTestId("sandbox-query-compiled-sql"),
      ).toBeInTheDocument();
      await save();

      expect(onSave).toHaveBeenCalledWith({
        id: 1,
        group_id: 1,
        table_id: PEOPLE_ID,
        attribute_remappings: {},
        dataset_query: QUERY_OVER_NATIVE_STAGE,
        source_question_id: TEST_CARD.id,
      });
    });

    it("should show a refusal as an alert and keep the existing query", async () => {
      const { onSave } = await setup({
        shouldMockQuestions: true,
        policy: QUERY_POLICY,
        closeResponse: {
          status: "refused",
          message:
            "Cannot close the query: the segment “Expensive” does not exist.",
        },
      });

      await copyTestCard();

      expect(await screen.findByRole("alert")).toHaveTextContent(
        "Cannot close the query: the segment “Expensive” does not exist.",
      );
      expect(screen.getByTestId("sandbox-query-notebook")).toBeInTheDocument();
      expect(screen.getByText("foo")).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
      expect(onSave).not.toHaveBeenCalled();
    });

    it("should send an edited copy as a query alone", async () => {
      const { onSave } = await setup({
        shouldMockQuestions: true,
        policy: NATIVE_POLICY,
        closeResponse: {
          status: "closed",
          dataset_query: TEST_CARD.dataset_query,
        },
      });

      await copyTestCard();
      const editor = await editQuery();
      await addRowLimit(editor);
      await done();

      await waitFor(() => expect(onSave).toHaveBeenCalledTimes(1));
      const [write] = onSave.mock.calls[0];
      expect(write.dataset_query).toBeDefined();
      expect(write.dataset_query).not.toEqual(TEST_CARD.dataset_query);
      expect(write.source_question_id).toBeUndefined();
    });

    it("should keep the source question when the copy is opened in the editor and left unchanged", async () => {
      const { onSave } = await setup({
        shouldMockQuestions: true,
        policy: NATIVE_POLICY,
        closeResponse: {
          status: "closed",
          dataset_query: TEST_CARD.dataset_query,
        },
      });

      await copyTestCard();
      await editQuery();
      await done();

      await waitFor(() => expect(onSave).toHaveBeenCalledTimes(1));
      expect(onSave).toHaveBeenCalledWith({
        id: 1,
        group_id: 1,
        table_id: PEOPLE_ID,
        attribute_remappings: {},
        dataset_query: TEST_CARD.dataset_query,
        source_question_id: TEST_CARD.id,
      });
    });

    it("should keep a staged copy when reopened from an unsaved draft", async () => {
      const { onSave } = await setup({
        policy: ATTRIBUTE_ONLY_POLICY,
        draft: {
          id: 1,
          table_id: PEOPLE_ID,
          group_id: 1,
          dataset_query: COPIED_NATIVE_QUERY,
          source_question_id: TEST_CARD.id,
          attribute_remappings: {},
        },
      });

      expect(screen.getByTestId("sandbox-query-sql")).toHaveTextContent(
        COPIED_NATIVE_SQL,
      );

      await save();

      expect(onSave).toHaveBeenCalledWith({
        id: 1,
        group_id: 1,
        table_id: PEOPLE_ID,
        attribute_remappings: {},
        dataset_query: COPIED_NATIVE_QUERY,
        source_question_id: TEST_CARD.id,
      });
    });
  });
  describe("failed conversion", () => {
    const findAlert = async () =>
      await screen.findByRole("alert", { name: "Sales can’t see People" });

    it("should say the old question would close now, and offer to review it", async () => {
      await setup({
        policy: FAILED_POLICY,
        failure: { status: "closes", source_question: OLD_QUESTION },
      });

      const alert = await findAlert();
      expect(within(alert).getByText(FAILURE_LEAD)).toBeInTheDocument();
      expect(
        within(alert).getByText(
          "Members of Sales are blocked from People until you give this sandbox a query again.",
        ),
      ).toBeInTheDocument();
      expect(
        await within(alert).findByText(
          "Whatever stopped the conversion has since been fixed: the question this sandbox used, “Customers by state”, would work as it is now.",
        ),
      ).toBeInTheDocument();
      expect(
        within(alert).getByText("Open the old query, check it, and save."),
      ).toBeInTheDocument();
      expect(
        within(alert).getByText(
          "Opening the old query keeps this sandbox’s attribute remappings. A new query starts without them.",
        ),
      ).toBeInTheDocument();
      expect(
        within(alert).getByRole("button", { name: "Review the old query" }),
      ).toBeInTheDocument();
    });

    it("should say the old question was deleted, and offer no repair", async () => {
      await setup({ policy: FAILED_POLICY, failure: { status: "deleted" } });

      const alert = await findAlert();
      expect(
        await within(alert).findByText(
          "The question this sandbox used has since been deleted.",
        ),
      ).toBeInTheDocument();
      expect(within(alert).getByText("Write a new query.")).toBeInTheDocument();
      expect(
        within(alert).getByText(
          "A new query starts without this sandbox’s attribute remappings.",
        ),
      ).toBeInTheDocument();
      expect(within(alert).queryByRole("button")).not.toBeInTheDocument();
    });

    it("should carry the backend's refusal, and offer to fix the old query", async () => {
      await setup({
        policy: FAILED_POLICY,
        failure: {
          status: "refused",
          message:
            "Cannot close the query: the segment with ID 3 does not exist.",
          source_question: OLD_QUESTION,
        },
      });

      const alert = await findAlert();
      expect(
        await within(alert).findByText(
          "The question this sandbox used, “Customers by state”, can’t be used as a sandbox query. Error details: “Cannot close the query: the segment with ID 3 does not exist.”",
        ),
      ).toBeInTheDocument();
      expect(
        within(alert).getByText("Change the query, or write a new one."),
      ).toBeInTheDocument();
      expect(
        within(alert).getByRole("button", { name: "Fix the old query" }),
      ).toBeInTheDocument();
    });

    it("should not show the remappings while the sandbox has no query", async () => {
      await setup({
        policy: FAILED_POLICY,
        failure: { status: "closes", source_question: OLD_QUESTION },
      });

      await findAlert();
      expect(screen.queryByText("Summary")).not.toBeInTheDocument();
      expect(screen.queryByText("foo")).not.toBeInTheDocument();
    });

    it("should open the old query unclosed with the remappings, and stage it once it closes", async () => {
      const { onSave } = await setup({
        policy: FAILED_POLICY,
        failure: { status: "closes", source_question: OLD_QUESTION },
        closeResponse: { status: "closed", dataset_query: COPIED_NATIVE_QUERY },
      });

      const alert = await findAlert();
      await userEvent.click(
        await within(alert).findByRole("button", {
          name: "Review the old query",
        }),
      );
      const editor = await screen.findByRole("dialog", {
        name: "Sandbox query",
      });
      expect(getSqlTextbox(editor)).toHaveValue(NATIVE_SQL);
      expect(await within(editor).findByText("State")).toBeInTheDocument();
      await done();

      await waitFor(() => expect(onSave).toHaveBeenCalledTimes(1));
      expect(getCloseBodies()).toEqual([
        { table_id: PEOPLE_ID, dataset_query: OLD_QUESTION.dataset_query },
      ]);
      expect(onSave).toHaveBeenCalledWith({
        id: 1,
        group_id: 1,
        table_id: PEOPLE_ID,
        attribute_remappings: NATIVE_POLICY.attribute_remappings,
        dataset_query: COPIED_NATIVE_QUERY,
      });
    });

    it("should show a refusal above the repair editor and stage nothing", async () => {
      const { onSave } = await setup({
        policy: FAILED_POLICY,
        failure: {
          status: "refused",
          message: "old refusal",
          source_question: OLD_QUESTION,
        },
        closeResponse: { status: "refused", message: "still refused" },
      });

      await userEvent.click(
        await within(await findAlert()).findByRole("button", {
          name: "Fix the old query",
        }),
      );
      const editor = await screen.findByRole("dialog", {
        name: "Sandbox query",
      });
      await done();

      const refusal = await within(editor).findByRole("alert", {
        name: "This query can’t be saved as a sandbox query yet",
      });
      expect(refusal).toHaveTextContent(
        "This query can’t be used as a sandbox query. Error details: “still refused” Change the query, or write a new one.",
      );
      expect(onSave).not.toHaveBeenCalled();
      expect(
        screen.getByRole("dialog", { name: "Sandbox query" }),
      ).toBeInTheDocument();
    });

    it("should start a new query without the remappings", async () => {
      const { onSave } = await setup({
        policy: FAILED_POLICY,
        failure: { status: "deleted" },
      });

      await findAlert();
      const editor = await startNewQuery("Use a native query");
      await typeSql(editor, "SELECT * FROM PEOPLE");
      await done();

      await waitFor(() => expect(onSave).toHaveBeenCalledTimes(1));
      const [write] = onSave.mock.calls[0];
      expect(write).toMatchObject({ id: 1, attribute_remappings: {} });
      expect(Lib.rawNativeQuery(getStagedQuery(write))).toBe(
        "SELECT * FROM PEOPLE",
      );
    });
  });
});
