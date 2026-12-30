import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { createMockMetadata } from "__support__/metadata";
import {
  setupAdhocQueryEndpoint,
  setupAdhocQueryMetadataEndpoint,
  setupCardQueryMetadataEndpoint,
  setupCardsEndpoints,
  setupCollectionsEndpoints,
  setupCopySandboxQuestionsEndpoint,
  setupDatabasesEndpoints,
  setupNativeQuerySnippetEndpoints,
  setupRecentViewsAndSelectionsEndpoints,
  setupRereadSandboxSnapshotsEndpoint,
  setupTranslateSandboxQueryEndpoint,
  setupUserAttributesEndpoint,
  setupValidateSandboxEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  waitForLoaderToBeRemoved,
  within,
} from "__support__/ui";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import { PLUGIN_ADMIN_PERMISSIONS_TABLE_GROUP_ROUTES } from "metabase/plugins";
import { Outlet, Route } from "metabase/router";
import { defer } from "metabase/utils/promise";
import { checkNotNull } from "metabase/utils/types";
import { registerVisualizations } from "metabase/visualizations/register";
import type { SandboxDraft } from "metabase-enterprise/sandboxes/types";
import * as Lib from "metabase-lib";
import {
  SAMPLE_PROVIDER,
  createMetadataProvider,
} from "metabase-lib/test-helpers";
import type {
  CopySandboxQuestionsResponse,
  DatabaseFeature,
  DatasetQuery,
  GroupTableAccessPolicy,
  ParameterTarget,
  RereadSandboxSnapshotsResponse,
  SandboxQuestion,
  TranslateSandboxQueryRequest,
  TranslateSandboxQueryResponse,
} from "metabase-types/api";
import {
  COMMON_DATABASE_FEATURES,
  createMockCard,
  createMockCardQueryMetadata,
  createMockCollection,
  createMockColumn,
  createMockDataset,
  createMockGroup,
  createMockGroupTableAccessPolicy,
  createMockSandboxQuestion,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";
import {
  PEOPLE,
  PEOPLE_ID,
  PRODUCTS,
  PRODUCTS_ID,
  SAMPLE_DB_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import EditSandboxingModal from "./EditSandboxingModal";

const QUERY_MODE_LABEL = "Use a query to create a custom view for this table";

const attributes = ["foo", "bar"];
const params = {
  groupId: 1,
  tableId: PEOPLE_ID,
};

const EDITABLE_ROOT_COLLECTION = createMockCollection({
  ...ROOT_COLLECTION,
  can_write: true,
});

const PEOPLE_QUERY = Lib.toJsQuery(
  Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [{ source: { type: "table", id: PEOPLE_ID } }],
  }),
);

const TEST_CARD = createMockCard({
  id: 1,
  name: "saved question",
  can_write: true,
  collection_id: null,
  database_id: SAMPLE_DB_ID,
  dataset_query: PEOPLE_QUERY,
});

const TOP_QUESTION_ID = 100;

const createTopQuestion = (
  query: GroupTableAccessPolicy["questions"][0]["query"],
  questionIds: number[] = [],
) =>
  createMockSandboxQuestion({
    id: TOP_QUESTION_ID,
    name: "Query of the sandbox",
    query,
    question_ids: questionIds,
  });

const QUERY_POLICY = createMockGroupTableAccessPolicy({
  id: 1,
  table_id: PEOPLE_ID,
  group_id: 1,
  permission_id: 50,
  attribute_remappings: {
    foo: ["dimension", ["field", PEOPLE.EMAIL, null], { "stage-number": 0 }],
  },
  questions: [createTopQuestion(PEOPLE_QUERY)],
});

const NATIVE_SQL = "SELECT * FROM PEOPLE WHERE STATE = {{state}}";

const NATIVE_POLICY = createMockGroupTableAccessPolicy({
  id: 1,
  table_id: PEOPLE_ID,
  group_id: 1,
  permission_id: 50,
  attribute_remappings: {
    foo: ["variable", ["template-tag", "state"]],
  },
  questions: [
    createTopQuestion(
      Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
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
    ),
  ],
});

const LOWER_SNAPSHOT = createMockSandboxQuestion({
  id: 12,
  name: "lower snapshot",
  source_question_id: 3,
  query: PEOPLE_QUERY,
});

const SNAPSHOT = createMockSandboxQuestion({
  id: 11,
  name: "snapshot of the saved question",
  source_question_id: TEST_CARD.id,
  query: PEOPLE_QUERY,
  question_ids: [LOWER_SNAPSHOT.id],
});

const SNAPSHOT_CARD = createMockCard({
  id: SNAPSHOT.id,
  name: SNAPSHOT.name,
  database_id: SAMPLE_DB_ID,
  dataset_query: PEOPLE_QUERY,
});

const ORIGINAL_NAMES: Record<number, string> = {
  [TEST_CARD.id]: TEST_CARD.name,
  [LOWER_SNAPSHOT.source_question_id ?? 0]: "lower original",
};

/** The columns of every snapshot when it was copied: fewer than its original's now. */
const FROZEN_COLUMNS = [
  createMockColumn({
    id: PEOPLE.ID,
    name: "ID",
    display_name: "ID",
    table_id: PEOPLE_ID,
    base_type: "type/BigInteger",
    effective_type: "type/BigInteger",
    semantic_type: "type/PK",
    field_ref: ["field", PEOPLE.ID, null],
    source: "fields",
  }),
  createMockColumn({
    id: PEOPLE.EMAIL,
    name: "EMAIL",
    display_name: "Email",
    table_id: PEOPLE_ID,
    base_type: "type/Text",
    effective_type: "type/Text",
    semantic_type: "type/Email",
    field_ref: ["field", PEOPLE.EMAIL, null],
    source: "fields",
  }),
];

const SNAPSHOT_QUERY = Lib.toJsQuery(
  Lib.createTestQuery(
    createMetadataProvider({
      metadata: createMockMetadata({
        databases: [createSampleDatabase()],
        questions: [SNAPSHOT_CARD],
      }),
    }),
    { stages: [{ source: { type: "card", id: SNAPSHOT.id } }] },
  ),
);

const SNAPSHOT_POLICY = createMockGroupTableAccessPolicy({
  id: 1,
  table_id: PEOPLE_ID,
  group_id: 1,
  permission_id: 50,
  questions: [
    createTopQuestion(SNAPSHOT_QUERY, [SNAPSHOT.id]),
    SNAPSHOT,
    LOWER_SNAPSHOT,
  ],
});

const COPY_OF_TEST_CARD = createMockSandboxQuestion({
  id: 10,
  name: TEST_CARD.name,
  source_question_id: TEST_CARD.id,
  query: SNAPSHOT_QUERY,
  question_ids: [SNAPSHOT.id],
});

const createCardTagQuery = (cardId: number, slug: string) =>
  Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
    query: `SELECT * FROM {{#${cardId}-${slug}}}`,
    templateTags: {
      [`#${cardId}-${slug}`]: {
        id: "card-tag",
        name: `#${cardId}-${slug}`,
        "display-name": `#${cardId} ${slug}`,
        type: "card",
        "card-id": cardId,
      },
    },
  });

const NATIVE_CARD_TAG_POLICY = createMockGroupTableAccessPolicy({
  id: 1,
  table_id: PEOPLE_ID,
  group_id: 1,
  permission_id: 50,
  questions: [
    createTopQuestion(createCardTagQuery(TEST_CARD.id, "saved-question")),
  ],
});

const NATIVE_SNAPSHOT_TAG_QUERY = createCardTagQuery(
  SNAPSHOT.id,
  "saved-question",
);

const ATTRIBUTE_ONLY_POLICY = createMockGroupTableAccessPolicy({
  id: 1,
  table_id: PEOPLE_ID,
  group_id: 1,
  permission_id: 50,
  attribute_remappings: {
    foo: ["dimension", ["field", PEOPLE.ID, null]],
  },
});

const replaceCardIds = (value: unknown, ids: Map<number, number>): unknown => {
  if (typeof value === "string") {
    return Array.from(ids).reduce(
      (text, [from, to]) =>
        text
          .replaceAll(`#${from}-`, `#${to}-`)
          .replaceAll(`#${from} `, `#${to} `),
      value,
    );
  }
  if (Array.isArray(value)) {
    return value.map((item) => replaceCardIds(item, ids));
  }
  if (value != null && typeof value === "object") {
    return Object.fromEntries(
      Object.entries(value).map(([key, item]) => [
        replaceCardIds(key, ids),
        (key === "source-card" || key === "card-id") && typeof item === "number"
          ? (ids.get(item) ?? item)
          : replaceCardIds(item, ids),
      ]),
    );
  }
  return value;
};

/** Stands in for the server: translates between the snapshots among `questions` and their originals. */
const createTranslator =
  (questions: SandboxQuestion[]) =>
  ({
    query,
    snapshot_ids,
    to,
  }: TranslateSandboxQueryRequest): TranslateSandboxQueryResponse => {
    const snapshots = questions.filter(
      ({ id, source_question_id }) =>
        snapshot_ids.includes(id) && source_question_id != null,
    );
    const pairs = snapshots.map(
      ({ id, source_question_id }) =>
        [id, checkNotNull(source_question_id)] as const,
    );
    if (to === "snapshots") {
      return {
        // replaceCardIds keeps the shape of the query
        query: replaceCardIds(
          query,
          new Map(pairs.map(([id, source]) => [source, id])),
        ) as DatasetQuery,
      };
    }
    return {
      // replaceCardIds keeps the shape of the query
      query: replaceCardIds(query, new Map(pairs)) as DatasetQuery,
      cards: snapshots.map((snapshot) => ({
        ...SNAPSHOT_CARD,
        id: checkNotNull(snapshot.source_question_id),
        name: ORIGINAL_NAMES[checkNotNull(snapshot.source_question_id)] ?? "",
        result_metadata: FROZEN_COLUMNS,
      })),
    };
  };

interface SetupOpts {
  shouldMockQuestions?: boolean;
  policy?: GroupTableAccessPolicy;
  draft?: SandboxDraft;
  features?: DatabaseFeature[];
  copyResponse?: CopySandboxQuestionsResponse;
  copyError?: string;
  /** Controlled resolution for a copy. */
  pendingCopy?: Promise<CopySandboxQuestionsResponse>;
  rereadResponse?: RereadSandboxSnapshotsResponse;
  /** The refusal of a translation to snapshot ids. */
  translateError?: string;
  /** Controlled resolution for translating to original ids. */
  translateOriginals?: Promise<TranslateSandboxQueryResponse>;
  validateError?: { message: string; error_code: string };
}

const setup = async ({
  shouldMockQuestions = false,
  policy = undefined,
  draft = undefined,
  features = COMMON_DATABASE_FEATURES,
  copyResponse,
  copyError,
  pendingCopy,
  rereadResponse,
  translateError,
  translateOriginals,
  validateError,
}: SetupOpts = {}) => {
  mockGetBoundingClientRect();
  const knownQuestions = [
    ...(policy?.questions ?? []),
    ...(draft?.questions ?? []),
    ...(copyResponse?.questions ?? []),
    ...(rereadResponse?.questions ?? []),
  ];
  const database = createSampleDatabase({ features: features });

  setupDatabasesEndpoints([database]);
  setupCollectionsEndpoints({
    collections: [EDITABLE_ROOT_COLLECTION],
    rootCollection: EDITABLE_ROOT_COLLECTION,
  });

  setupRecentViewsAndSelectionsEndpoints([]);
  setupNativeQuerySnippetEndpoints();
  setupAdhocQueryEndpoint(createMockDataset());
  fetchMock.post("path:/api/dataset/native", { query: "SELECT 1" });
  setupAdhocQueryMetadataEndpoint(
    createMockCardQueryMetadata({
      databases: [database],
      cards: [TEST_CARD],
    }),
  );

  if (copyError != null) {
    fetchMock.post("path:/api/mt/gtap/copy", {
      status: 400,
      body: { message: copyError },
    });
  } else if (pendingCopy != null) {
    fetchMock.post("path:/api/mt/gtap/copy", () => pendingCopy);
  } else if (copyResponse != null) {
    setupCopySandboxQuestionsEndpoint(copyResponse);
  }
  if (rereadResponse != null) {
    setupRereadSandboxSnapshotsEndpoint(rereadResponse);
  }
  const translator = createTranslator(knownQuestions);
  if (translateOriginals != null) {
    fetchMock.post("path:/api/mt/gtap/translate", () => translateOriginals);
  } else if (translateError != null) {
    fetchMock.post("path:/api/mt/gtap/translate", (call) =>
      JSON.parse(String(call.options.body)).to === "snapshots"
        ? { status: 400, body: { message: translateError } }
        : translator(JSON.parse(String(call.options.body))),
    );
  } else {
    setupTranslateSandboxQueryEndpoint(translator);
  }
  if (validateError != null) {
    fetchMock.post("path:/api/mt/gtap/validate", {
      status: 400,
      body: validateError,
    });
  } else {
    setupValidateSandboxEndpoint();
  }
  fetchMock.get(
    "path:/api/permissions/group/1",
    createMockGroup({ members: [] }),
  );

  if (shouldMockQuestions) {
    fetchMock.get("path:/api/collection/root/items", {
      data: [
        {
          id: TEST_CARD.id,
          name: TEST_CARD.name,
          model: "card",
          database_id: TEST_CARD.database_id,
        },
      ],
    });
    fetchMock.get("path:/api/collection/1/items", {
      data: [],
    });
    fetchMock.get("path:/api/collection/1", EDITABLE_ROOT_COLLECTION);
    setupCardsEndpoints([TEST_CARD, SNAPSHOT_CARD]);
    setupCardQueryMetadataEndpoint(
      TEST_CARD,
      createMockCardQueryMetadata({
        databases: [database],
      }),
    );
  }

  const onSave = jest.fn<void, [SandboxDraft]>();

  const { store } = renderWithProviders(
    <EditSandboxingModal
      onCancel={jest.fn<void, []>()}
      onSave={onSave}
      attributes={attributes}
      params={params}
      policy={policy}
      draft={draft}
    />,
  );

  await waitForLoaderToBeRemoved();

  return { onSave, store };
};

const DATA_GROUP_ID = 4;

interface SetupRouteOpts {
  target: ParameterTarget;
}

/**
 * Opens the policy of the data group on Products through the real modal route
 * the permissions editor navigates to, so the policy comes from the gtap
 * endpoint rather than from props.
 */
const setupRoute = async ({ target }: SetupRouteOpts) => {
  mockGetBoundingClientRect();
  const database = createSampleDatabase();
  setupDatabasesEndpoints([database]);
  setupAdhocQueryMetadataEndpoint(
    createMockCardQueryMetadata({ databases: [database] }),
  );
  setupUserAttributesEndpoint(["attr_uid", "attr_cat"]);
  fetchMock.get(
    `path:/api/permissions/group/${DATA_GROUP_ID}`,
    createMockGroup({ id: DATA_GROUP_ID, name: "data", members: [] }),
  );

  const policy = createMockGroupTableAccessPolicy({
    id: 7,
    group_id: DATA_GROUP_ID,
    table_id: PRODUCTS_ID,
    permission_id: null,
    attribute_remappings: { attr_cat: target },
  });
  fetchMock.get("path:/api/mt/gtap", (call) => {
    const params = new URL(call.url).searchParams;
    const isPolicyRequest =
      params.get("group_id") === String(DATA_GROUP_ID) &&
      params.get("table_id") === String(PRODUCTS_ID);
    return { status: 200, body: isPolicyRequest ? policy : null };
  });

  renderWithProviders(
    <Route
      path="/admin/permissions/data/database/:databaseId/schema/:schemaName/table/:tableId"
      element={<Outlet />}
    >
      {PLUGIN_ADMIN_PERMISSIONS_TABLE_GROUP_ROUTES}
    </Route>,
    {
      withRouter: true,
      initialRoute: `/admin/permissions/data/database/${SAMPLE_DB_ID}/schema/PUBLIC/table/${PRODUCTS_ID}/segmented/group/${DATA_GROUP_ID}`,
      storeInitialState: createMockState({
        settings: mockSettings({
          "token-features": createMockTokenFeatures({ sandboxes: true }),
        }),
      }),
    },
  );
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
    await within(picker).findByRole("link", { name: /saved question/i }),
  );
  await userEvent.click(
    await within(picker).findByRole("button", { name: "Copy query" }),
  );
  await waitFor(() =>
    expect(screen.queryByTestId("entity-picker-modal")).not.toBeInTheDocument(),
  );
};

const getCopyBodies = () =>
  fetchMock.callHistory
    .calls("path:/api/mt/gtap/copy")
    .map((call): unknown => JSON.parse(String(call.options.body)));

const getRereadBodies = () =>
  fetchMock.callHistory
    .calls("path:/api/mt/gtap/reread")
    .map((call): unknown => JSON.parse(String(call.options.body)));

const getTranslateBodies = () =>
  fetchMock.callHistory
    .calls("path:/api/mt/gtap/translate")
    .map(
      (call): TranslateSandboxQueryRequest =>
        JSON.parse(String(call.options.body)),
    );

const getRunQueries = () =>
  fetchMock.callHistory
    .calls("path:/api/dataset")
    .map((call): unknown => JSON.parse(String(call.options.body)));

const getCompiledQueries = () =>
  fetchMock.callHistory.calls("path:/api/dataset/native").map((call) =>
    Lib.fromJsQuery(
      SAMPLE_PROVIDER,
      // The body of a compilation is a dataset query
      JSON.parse(String(call.options.body)) as DatasetQuery,
    ),
  );

const getQueryMetadataBodies = () =>
  fetchMock.callHistory
    .calls("path:/api/dataset/query_metadata")
    .map((call): unknown => JSON.parse(String(call.options.body)));

const save = async () => {
  await waitFor(() =>
    expect(screen.getByRole("button", { name: "Save" })).toBeEnabled(),
  );
  await userEvent.click(screen.getByRole("button", { name: "Save" }));
  await waitFor(() =>
    expect(screen.getByRole("button", { name: "Save" })).toBeEnabled(),
  );
};

const getValidatedWrites = () =>
  fetchMock.callHistory
    .calls("path:/api/mt/gtap/validate")
    .map((call): unknown => JSON.parse(String(call.options.body)));

const getEditor = () => screen.findByRole("dialog", { name: "Sandbox query" });

const editQuery = async () => {
  await userEvent.click(
    await screen.findByRole("button", { name: /Edit query/ }),
  );
  return await getEditor();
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
  await waitFor(() =>
    expect(
      screen.queryByRole("dialog", { name: "Sandbox query" }),
    ).not.toBeInTheDocument(),
  );
};

const startNewQuery = async (entry: string) => {
  await userEvent.click(
    await screen.findByRole("button", { name: /New query/ }),
  );
  await userEvent.click(
    await screen.findByRole("menuitem", { name: new RegExp(entry) }),
  );
  return await getEditor();
};

const useSandboxQueryMode = async () => {
  await userEvent.click(await screen.findByText(QUERY_MODE_LABEL));
};

const getSqlTextbox = (editor: HTMLElement) =>
  within(within(editor).getByTestId("mock-native-query-editor")).getByRole(
    "textbox",
  );

const typeSql = async (editor: HTMLElement, sql: string) => {
  await userEvent.type(getSqlTextbox(editor), sql);
};

const getSavedDraft = (onSave: jest.Mock<void, [SandboxDraft]>) => {
  expect(onSave).toHaveBeenCalledTimes(1);
  return onSave.mock.calls[0][0];
};

const getWrittenQuery = (draft: SandboxDraft) =>
  Lib.fromJsQuery(SAMPLE_PROVIDER, checkNotNull(draft.write.query));

registerVisualizations();

describe("EditSandboxingModal", () => {
  afterEach(() => {
    jest.clearAllMocks();
  });

  describe("filtering by a column", () => {
    it("should stage a column filter without a query", async () => {
      const { onSave } = await setup();

      expect(
        screen.getByText("Filter by a column in the table"),
      ).toBeInTheDocument();
      expect(await screen.findByText(QUERY_MODE_LABEL)).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();

      await userEvent.click(await screen.findByText("Pick a column"));
      await userEvent.click(await screen.findByText("ID"));
      await userEvent.click(
        screen.getByPlaceholderText("Pick a user attribute"),
      );
      await userEvent.click(await screen.findByText("foo"));
      await save();

      expect(getSavedDraft(onSave)).toEqual({
        write: {
          attribute_remappings: {
            foo: [
              "dimension",
              ["field", PEOPLE.ID, { "base-type": "type/BigInteger" }],
              { "stage-number": 0 },
            ],
          },
          group_id: 1,
          table_id: PEOPLE_ID,
        },
        questions: [],
      });
    });

    it("should not offer a query when the database does not support it", async () => {
      await setup({ features: [] });

      expect(
        screen.queryByText("Filter by a column in the table"),
      ).not.toBeInTheDocument();
      expect(screen.queryByText(QUERY_MODE_LABEL)).not.toBeInTheDocument();
      expect(await screen.findByText("Pick a column")).toBeInTheDocument();
    });

    it("should send no query when only the remappings of an attribute-only sandbox change", async () => {
      const { onSave } = await setup({ policy: ATTRIBUTE_ONLY_POLICY });

      await userEvent.click(await screen.findByLabelText("Remove mapping"));
      await userEvent.click(await screen.findByText("Add a filter"));
      await userEvent.click(await screen.findByText("Pick a column"));
      await userEvent.click(await screen.findByText("Name"));
      await userEvent.click(
        screen.getByPlaceholderText("Pick a user attribute"),
      );
      await userEvent.click(await screen.findByText("bar"));
      await save();

      const { write } = getSavedDraft(onSave);
      expect(write).not.toHaveProperty("query");
      expect(write).not.toHaveProperty("source_question_id");
      expect(Object.keys(write.attribute_remappings ?? {})).toEqual(["bar"]);
    });

    it("should send a null query when a sandbox with a query becomes a column filter", async () => {
      const { onSave } = await setup({ policy: QUERY_POLICY });

      await userEvent.click(
        await screen.findByText("Filter by a column in the table"),
      );
      await save();

      expect(getSavedDraft(onSave)).toEqual({
        write: {
          id: 1,
          group_id: 1,
          table_id: PEOPLE_ID,
          attribute_remappings: QUERY_POLICY.attribute_remappings,
          query: null,
        },
        questions: [],
      });
    });
  });

  describe("switching a query to a column filter that cannot use its remappings", () => {
    const chooseColumnFilter = async () => {
      await userEvent.click(
        await screen.findByText("Filter by a column in the table"),
      );
    };

    const pickStateColumn = async () => {
      await userEvent.click(await screen.findByText("Pick a column"));
      await userEvent.click(await screen.findByText("State"));
      await userEvent.click(
        screen.getByPlaceholderText("Pick a user attribute"),
      );
      await userEvent.click(await screen.findByText("foo"));
    };

    it("should drop a remapping to a variable, and refuse to save until a column is picked", async () => {
      const { onSave } = await setup({ policy: NATIVE_POLICY });

      await chooseColumnFilter();
      expect(await screen.findByText("Pick a column")).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();

      await pickStateColumn();
      await save();

      expect(getSavedDraft(onSave).write).toEqual({
        id: 1,
        group_id: 1,
        table_id: PEOPLE_ID,
        attribute_remappings: {
          foo: [
            "dimension",
            ["field", PEOPLE.STATE, { "base-type": "type/Text" }],
            { "stage-number": 0 },
          ],
        },
        query: null,
      });
    });

    it("should keep a remapping to a column beside a dropped one", async () => {
      const column: ParameterTarget = [
        "dimension",
        ["field", PEOPLE.EMAIL, null],
        { "stage-number": 0 },
      ];
      const { onSave } = await setup({
        policy: {
          ...NATIVE_POLICY,
          attribute_remappings: {
            ...NATIVE_POLICY.attribute_remappings,
            bar: column,
            baz: ["dimension", ["template-tag", "state"]],
          },
        },
      });

      await chooseColumnFilter();
      await save();

      expect(getSavedDraft(onSave).write).toMatchObject({
        attribute_remappings: { bar: column },
        query: null,
      });
      expect(
        Object.keys(getSavedDraft(onSave).write.attribute_remappings ?? {}),
      ).toEqual(["bar"]);
    });

    it("should bring the variable's remapping back when the admin returns to the query, also after picking a column", async () => {
      await setup({ policy: NATIVE_POLICY });

      await chooseColumnFilter();
      await pickStateColumn();
      await useSandboxQueryMode();

      const remappings = await screen.findByRole("region", {
        name: "Attribute remappings",
      });
      expect(within(remappings).getByRole("listitem")).toHaveTextContent(
        "state variable = foo",
      );
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
    });

    it("should drop a remapping to a column of a later stage, and bring it back with the query", async () => {
      await setup({
        policy: {
          ...QUERY_POLICY,
          attribute_remappings: {
            foo: [
              "dimension",
              ["field", PEOPLE.EMAIL, null],
              { "stage-number": 1 },
            ],
          },
          questions: [
            createTopQuestion(
              Lib.toJsQuery(
                Lib.appendStage(Lib.fromJsQuery(SAMPLE_PROVIDER, PEOPLE_QUERY)),
              ),
            ),
          ],
        },
      });

      await chooseColumnFilter();
      expect(await screen.findByText("Pick a column")).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();

      await useSandboxQueryMode();
      const remappings = await screen.findByRole("region", {
        name: "Attribute remappings",
      });
      await waitFor(() =>
        expect(within(remappings).getByRole("listitem")).toHaveTextContent(
          "Email field = foo",
        ),
      );
    });

    it("should bring the variable's remapping back over a staged column filter", async () => {
      const { onSave } = await setup({
        policy: NATIVE_POLICY,
        draft: {
          write: {
            id: 1,
            table_id: PEOPLE_ID,
            group_id: 1,
            query: null,
            attribute_remappings: QUERY_POLICY.attribute_remappings,
          },
          questions: [],
        },
      });

      await useSandboxQueryMode();
      await save();

      expect(getSavedDraft(onSave).write).toEqual({
        id: 1,
        table_id: PEOPLE_ID,
        group_id: 1,
        attribute_remappings: NATIVE_POLICY.attribute_remappings,
      });
    });
  });

  describe("checking the sandbox on Save", () => {
    it("should check the write with the server, then stage it", async () => {
      const { onSave } = await setup({ policy: QUERY_POLICY });
      await userEvent.click(
        await screen.findByText("Filter by a column in the table"),
      );
      await save();

      const { write } = getSavedDraft(onSave);
      expect(getValidatedWrites()).toEqual([write]);
    });

    it("should keep the modal open and show why the server refuses the write", async () => {
      const { onSave } = await setup({
        policy: QUERY_POLICY,
        validateError: {
          message: "The sandbox's query reads another database.",
          error_code: "other-database",
        },
      });
      await userEvent.click(
        await screen.findByText("Filter by a column in the table"),
      );
      await save();

      expect(
        await screen.findByText("The sandbox's query reads another database."),
      ).toBeInTheDocument();
      expect(getValidatedWrites()).toHaveLength(1);
      expect(onSave).not.toHaveBeenCalled();
      expect(screen.getByRole("button", { name: "Save" })).toBeEnabled();
    });
  });

  describe("a new query", () => {
    it("should stage a new notebook query on the sandboxed table", async () => {
      const { onSave } = await setup();

      await useSandboxQueryMode();
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
      const editor = await startNewQuery("Use the notebook editor");
      const dataStep = await within(editor).findByTestId("step-data-0-0");
      expect(await within(dataStep).findByText("People")).toBeInTheDocument();
      await done();

      expect(onSave).not.toHaveBeenCalled();
      expect(
        await screen.findByTestId("sandbox-query-preview"),
      ).toBeInTheDocument();
      await save();

      const draft = getSavedDraft(onSave);
      expect(draft.write).toMatchObject({
        group_id: 1,
        table_id: PEOPLE_ID,
        attribute_remappings: {},
        source_question_id: null,
      });
      expect(draft.questions).toEqual([]);
      const query = getWrittenQuery(draft);
      expect(Lib.queryDisplayInfo(query).isNative).toBe(false);
      expect(Lib.primarySourceTableId(query)).toBe(PEOPLE_ID);
      expect(getCopyBodies()).toEqual([]);
    });

    it("should stage a new native query in place of the stored one", async () => {
      const { onSave } = await setup({ policy: NATIVE_POLICY });

      const editor = await startNewQuery("Use a native query");
      expect(getSqlTextbox(editor)).toHaveValue("");
      expect(within(editor).queryByText("foo")).not.toBeInTheDocument();
      await typeSql(editor, "SELECT * FROM PEOPLE");
      await done();
      await save();

      const draft = getSavedDraft(onSave);
      expect(draft.write).toMatchObject({
        id: 1,
        attribute_remappings: {},
        source_question_id: null,
      });
      expect(Lib.rawNativeQuery(getWrittenQuery(draft))).toBe(
        "SELECT * FROM PEOPLE",
      );
    });

    it("should say that snippets, segments, and measures are copied in on save", async () => {
      await setup({ policy: NATIVE_POLICY });

      const editor = await editQuery();

      expect(
        within(editor).getByText(
          /Snippets, segments, and measures are copied in when you save/,
        ),
      ).toBeInTheDocument();
      expect(
        within(editor).queryByLabelText("SQL Snippets"),
      ).not.toBeInTheDocument();
    });

    it("should stage nothing when the editor is cancelled", async () => {
      const { onSave } = await setup({ policy: QUERY_POLICY });

      const editor = await editQuery();
      await addRowLimit(editor);
      await userEvent.click(
        within(editor).getByRole("button", { name: "Cancel" }),
      );
      await waitFor(() =>
        expect(
          screen.queryByRole("dialog", { name: "Sandbox query" }),
        ).not.toBeInTheDocument(),
      );

      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
      expect(onSave).not.toHaveBeenCalled();
    });
  });

  describe("editing the stored query", () => {
    it("should load the query of the top sandbox question, and stage the edited query with the questions it reads", async () => {
      const { onSave } = await setup({ policy: SNAPSHOT_POLICY });

      const editor = await editQuery();
      const dataStep = await within(editor).findByTestId("step-data-0-0");
      expect(
        await within(dataStep).findByText(TEST_CARD.name),
      ).toBeInTheDocument();
      await addRowLimit(editor);
      await done();
      await save();

      const draft = getSavedDraft(onSave);
      expect(draft.write).toMatchObject({ id: 1, table_id: PEOPLE_ID });
      expect(draft.write).not.toHaveProperty("source_question_id");
      const query = getWrittenQuery(draft);
      expect(Lib.primarySourceCardId(query)).toBe(SNAPSHOT.id);
      expect(Lib.currentLimit(query, -1)).toBe(10);
      expect(draft.questions).toEqual([SNAPSHOT, LOWER_SNAPSHOT]);
      expect(getCopyBodies()).toEqual([]);
      expect(getTranslateBodies()).toContainEqual({
        query: SNAPSHOT_QUERY,
        snapshot_ids: [SNAPSHOT.id, LOWER_SNAPSHOT.id],
        to: "originals",
      });
      expect(getTranslateBodies()).toContainEqual(
        expect.objectContaining({
          snapshot_ids: [SNAPSHOT.id, LOWER_SNAPSHOT.id],
          to: "snapshots",
        }),
      );
    });

    it("should show the stored query with the original's id in the preview", async () => {
      await setup({ policy: SNAPSHOT_POLICY });

      const querySection = screen.getByRole("region", {
        name: "Sandbox query",
      });
      const preview = await within(querySection).findByTestId(
        "sandbox-query-preview",
      );
      expect(
        await within(preview).findByText(TEST_CARD.name),
      ).toBeInTheDocument();
      expect(
        within(preview).queryByText(SNAPSHOT.name),
      ).not.toBeInTheDocument();
      expect(getRunQueries()).toEqual([]);
    });

    it("should show the sandbox's field attribute remappings instead of Summary", async () => {
      await setup({ policy: QUERY_POLICY });

      expect(screen.queryByLabelText("Summary")).not.toBeInTheDocument();
      const remappingsSection = screen.getByRole("region", {
        name: "Attribute remappings",
      });
      await waitFor(() =>
        expect(
          within(remappingsSection).getByRole("listitem"),
        ).toHaveTextContent("Email field = foo"),
      );
    });

    it("should resolve field remappings on a snapshot-backed query via translated metadata without requesting snapshot ids", async () => {
      const { store } = await setup({
        policy: {
          ...SNAPSHOT_POLICY,
          attribute_remappings: {
            foo: [
              "dimension",
              ["field", PEOPLE.EMAIL, null],
              { "stage-number": 0 },
            ],
            bar: [
              "dimension",
              ["field", PEOPLE.NAME, null],
              { "stage-number": 0 },
            ],
          },
        },
      });

      const remappingsSection = screen.getByRole("region", {
        name: "Attribute remappings",
      });
      await waitFor(() => {
        const items = within(remappingsSection).getAllByRole("listitem");
        expect(items[0]).toHaveTextContent("Email field = foo");
        expect(items[1]).toHaveTextContent("Unknown field = bar");
      });

      const metadataBodies = getQueryMetadataBodies();
      expect(metadataBodies.length).toBeGreaterThan(0);
      for (const body of metadataBodies) {
        expect(JSON.stringify(body)).not.toContain(
          `"source-card":${SNAPSHOT.id}`,
        );
      }
      expect(store.getState().entities.questions[SNAPSHOT.id]).toBeUndefined();
    });

    it("should show a loading state instead of a dangling equals sign while translating a snapshot-backed query", async () => {
      const translation = defer<TranslateSandboxQueryResponse>();
      const policy: GroupTableAccessPolicy = {
        ...SNAPSHOT_POLICY,
        attribute_remappings: {
          foo: [
            "dimension",
            ["field", PEOPLE.EMAIL, null],
            { "stage-number": 0 },
          ],
        },
      };

      await setup({
        policy,
        translateOriginals: translation.promise,
      });

      const remappingsSection = screen.getByRole("region", {
        name: "Attribute remappings",
      });
      expect(within(remappingsSection).getByRole("listitem")).toHaveTextContent(
        "Loading… = foo",
      );
      expect(getQueryMetadataBodies()).toEqual([]);

      translation.resolve(
        createTranslator(policy.questions)({
          query: SNAPSHOT_QUERY,
          snapshot_ids: [SNAPSHOT.id, LOWER_SNAPSHOT.id],
          to: "originals",
        }),
      );

      await waitFor(() =>
        expect(
          within(remappingsSection).getByRole("listitem"),
        ).toHaveTextContent("Email field = foo"),
      );
    });

    it("should resolve multi-stage field remappings using stage-number and an ensured filter stage", async () => {
      const baseQuery = Lib.createTestQuery(SAMPLE_PROVIDER, {
        stages: [{ source: { type: "table", id: PEOPLE_ID } }],
      });
      const countOperator = checkNotNull(
        Lib.availableAggregationOperators(baseQuery, 0).find(
          (op) => Lib.displayInfo(baseQuery, 0, op).shortName === "count",
        ),
      );
      const stateColumn = checkNotNull(
        Lib.breakoutableColumns(baseQuery, 0).find(
          (column) => Lib.displayInfo(baseQuery, 0, column).name === "STATE",
        ),
      );
      const aggregatedQuery = Lib.toJsQuery(
        Lib.breakout(
          Lib.aggregate(baseQuery, 0, Lib.aggregationClause(countOperator)),
          0,
          stateColumn,
        ),
      );

      await setup({
        policy: createMockGroupTableAccessPolicy({
          id: 1,
          table_id: PEOPLE_ID,
          group_id: 1,
          permission_id: 50,
          attribute_remappings: {
            foo: [
              "dimension",
              ["field", PEOPLE.EMAIL, null],
              { "stage-number": 0 },
            ],
            bar: [
              "dimension",
              ["field", "count", { "base-type": "type/BigInteger" }],
              { "stage-number": 1 },
            ],
          },
          questions: [createTopQuestion(aggregatedQuery)],
        }),
      });

      const remappingsSection = screen.getByRole("region", {
        name: "Attribute remappings",
      });
      await waitFor(() => {
        const items = within(remappingsSection).getAllByRole("listitem");
        expect(items[0]).toHaveTextContent("Email field = foo");
        expect(items[1]).toHaveTextContent("Count field = bar");
      });
    });

    it("should show the sandbox's variable attribute remappings", async () => {
      await setup({ policy: NATIVE_POLICY });

      const remappingsSection = screen.getByRole("region", {
        name: "Attribute remappings",
      });
      expect(within(remappingsSection).getByRole("listitem")).toHaveTextContent(
        "state variable = foo",
      );
    });

    it("should show None when a query sandbox has no attribute remappings", async () => {
      await setup({ policy: SNAPSHOT_POLICY });

      expect(screen.queryByLabelText("Summary")).not.toBeInTheDocument();
      const remappingsSection = screen.getByRole("region", {
        name: "Attribute remappings",
      });
      expect(within(remappingsSection).getByText("None")).toBeInTheDocument();
      expect(
        within(remappingsSection).queryByRole("listitem"),
      ).not.toBeInTheDocument();
    });

    it("should offer the columns of the frozen copy as remapping targets", async () => {
      await setup({
        policy: {
          ...SNAPSHOT_POLICY,
          attribute_remappings: {
            foo: [
              "dimension",
              ["field", PEOPLE.EMAIL, null],
              { "stage-number": 0 },
            ],
          },
        },
      });

      const editor = await editQuery();
      await userEvent.click(
        await within(editor).findByRole("button", { name: "Email" }),
      );

      expect(
        await screen.findByRole("option", { name: "ID" }),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("option", { name: "Name" }),
      ).not.toBeInTheDocument();
    });

    it("should keep the stored query when Done is pressed with no change", async () => {
      await setup({ policy: SNAPSHOT_POLICY });

      await editQuery();
      await done();

      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
      expect(
        getTranslateBodies().filter(({ to }) => to === "snapshots"),
      ).toEqual([]);
    });

    it("should show why a query cannot read a question, and keep the editor open", async () => {
      const message =
        "Question 11 is a private copy of question 1 in a sandbox. Use question 1 instead.";
      await setup({ policy: SNAPSHOT_POLICY, translateError: message });

      const editor = await editQuery();
      await addRowLimit(editor);
      await userEvent.click(screen.getByRole("button", { name: "Done" }));

      expect(await within(editor).findByText(message)).toBeInTheDocument();
    });

    it("should send no query when only the remappings beside the query change", async () => {
      const { onSave } = await setup({ policy: QUERY_POLICY });

      const editor = await editQuery();
      await userEvent.click(
        await within(editor).findByLabelText("Remove mapping"),
      );
      await done();
      await save();

      expect(getSavedDraft(onSave)).toEqual({
        write: {
          id: 1,
          group_id: 1,
          table_id: PEOPLE_ID,
          attribute_remappings: {},
        },
        questions: [],
      });
    });

    it("should refuse Done while a remapping has no target", async () => {
      await setup({ policy: NATIVE_POLICY });

      const editor = await editQuery();
      expect(await within(editor).findByText("State")).toBeInTheDocument();
      await userEvent.clear(getSqlTextbox(editor));
      await typeSql(editor, "SELECT * FROM PEOPLE");
      expect(
        await within(editor).findByText("Pick a parameter"),
      ).toBeInTheDocument();
      await userEvent.click(screen.getByRole("button", { name: "Done" }));

      expect(
        await within(editor).findByText(
          "Each attribute remapping needs a target. Pick one, or remove the remapping.",
        ),
      ).toBeInTheDocument();
    });

    it("should keep a staged query and its questions when reopened from the page's draft", async () => {
      const stagedQuery = checkNotNull(SNAPSHOT_POLICY.questions[0].query);
      const { onSave } = await setup({
        policy: ATTRIBUTE_ONLY_POLICY,
        draft: {
          write: {
            id: 1,
            table_id: PEOPLE_ID,
            group_id: 1,
            query: stagedQuery,
            source_question_id: TEST_CARD.id,
            attribute_remappings: {},
          },
          questions: [SNAPSHOT, LOWER_SNAPSHOT],
        },
      });

      expect(
        await screen.findByTestId("sandbox-query-preview"),
      ).toBeInTheDocument();
      await save();

      expect(getSavedDraft(onSave)).toEqual({
        write: {
          id: 1,
          table_id: PEOPLE_ID,
          group_id: 1,
          query: stagedQuery,
          source_question_id: TEST_CARD.id,
          attribute_remappings: {},
        },
        questions: [SNAPSHOT, LOWER_SNAPSHOT],
      });
    });
  });

  describe("undoing a staged change", () => {
    it("should stage the stored query again over a staged column filter", async () => {
      const { onSave } = await setup({
        policy: QUERY_POLICY,
        draft: {
          write: {
            id: 1,
            table_id: PEOPLE_ID,
            group_id: 1,
            query: null,
            attribute_remappings: QUERY_POLICY.attribute_remappings,
          },
          questions: [],
        },
      });

      await useSandboxQueryMode();
      await save();

      expect(getSavedDraft(onSave).write).toEqual({
        id: 1,
        table_id: PEOPLE_ID,
        group_id: 1,
        attribute_remappings: QUERY_POLICY.attribute_remappings,
      });
    });

    it("should stage the stored remappings again over staged ones", async () => {
      const { onSave } = await setup({
        policy: ATTRIBUTE_ONLY_POLICY,
        draft: {
          write: {
            id: 1,
            table_id: PEOPLE_ID,
            group_id: 1,
            attribute_remappings: ATTRIBUTE_ONLY_POLICY.attribute_remappings,
          },
          questions: [],
        },
      });

      await save();

      expect(getSavedDraft(onSave).write.attribute_remappings).toEqual(
        ATTRIBUTE_ONLY_POLICY.attribute_remappings,
      );
    });
  });

  describe("copy a query from a question", () => {
    it("should not save while the question is being copied", async () => {
      const copyResponse = defer<CopySandboxQuestionsResponse>();
      const { onSave } = await setup({
        policy: QUERY_POLICY,
        shouldMockQuestions: true,
        draft: {
          write: {
            id: 1,
            table_id: PEOPLE_ID,
            group_id: 1,
            query: PEOPLE_QUERY,
            attribute_remappings: {},
          },
          questions: [],
        },
        pendingCopy: copyResponse.promise,
      });
      expect(await screen.findByRole("button", { name: "Save" })).toBeEnabled();

      await copyTestCard();
      expect(
        await screen.findByRole("button", { name: "Save" }),
      ).toBeDisabled();

      copyResponse.resolve({
        questions: [COPY_OF_TEST_CARD, SNAPSHOT, LOWER_SNAPSHOT],
        copy_ids: { [TEST_CARD.id]: COPY_OF_TEST_CARD.id },
      });
      await waitFor(() =>
        expect(screen.getByRole("button", { name: "Save" })).toBeEnabled(),
      );
      await save();
      expect(getSavedDraft(onSave).write.query).toEqual(
        COPY_OF_TEST_CARD.query,
      );
    });

    it("should copy the question, and stage the copy's query with the questions it reads", async () => {
      const { onSave } = await setup({
        policy: QUERY_POLICY,
        shouldMockQuestions: true,
        copyResponse: {
          questions: [COPY_OF_TEST_CARD, SNAPSHOT, LOWER_SNAPSHOT],
          copy_ids: { [TEST_CARD.id]: COPY_OF_TEST_CARD.id },
        },
      });

      await copyTestCard();
      expect(
        await screen.findByTestId("sandbox-query-preview"),
      ).toBeInTheDocument();
      await save();

      expect(getCopyBodies()).toEqual([{ card_ids: [TEST_CARD.id] }]);
      expect(getSavedDraft(onSave)).toEqual({
        write: {
          id: 1,
          group_id: 1,
          table_id: PEOPLE_ID,
          attribute_remappings: {},
          query: COPY_OF_TEST_CARD.query,
          source_question_id: TEST_CARD.id,
        },
        questions: [SNAPSHOT, LOWER_SNAPSHOT],
      });
    });

    it("should show why a question cannot be copied, and keep the stored query", async () => {
      const { onSave } = await setup({
        policy: QUERY_POLICY,
        shouldMockQuestions: true,
        copyError: "The snippet of {{snippet: gone}} does not exist.",
      });

      await copyTestCard();

      expect(
        await screen.findByText(
          "The snippet of {{snippet: gone}} does not exist.",
        ),
      ).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
      expect(onSave).not.toHaveBeenCalled();
    });
  });

  describe("re-reading a snapshot", () => {
    const lowerSnapshot = { ...LOWER_SNAPSHOT, state: "changed" } as const;
    const lowerCopy = createMockSandboxQuestion({
      id: 22,
      name: "lower snapshot, re-read",
      source_question_id: lowerSnapshot.source_question_id,
      query: PEOPLE_QUERY,
    });
    const upperCopy = createMockSandboxQuestion({
      ...SNAPSHOT,
      id: 21,
      question_ids: [lowerCopy.id],
    });
    const rereadQuery = createCardTagQuery(upperCopy.id, "saved-question");

    it("should stage the re-read query and its copies, and show them at once", async () => {
      const { onSave } = await setup({
        policy: {
          ...SNAPSHOT_POLICY,
          questions: [
            SNAPSHOT_POLICY.questions[0],
            { ...SNAPSHOT, state: "current" },
            lowerSnapshot,
          ],
        },
        rereadResponse: {
          questions: [lowerCopy, upperCopy],
          replacements: {
            [SNAPSHOT.id]: upperCopy.id,
            [lowerSnapshot.id]: lowerCopy.id,
          },
          added: [],
          dropped: [],
          query: rereadQuery,
        },
      });

      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
      await userEvent.click(
        within(
          await screen.findByRole("listitem", { name: "lower snapshot" }),
        ).getByRole("button", { name: "Re-read" }),
      );
      await userEvent.click(
        await within(
          await screen.findByRole("dialog", {
            name: "Re-read changed questions?",
          }),
        ).findByRole("button", { name: "Re-read" }),
      );

      expect(getRereadBodies()).toEqual([
        { query: SNAPSHOT_QUERY, snapshot_ids: [lowerSnapshot.id] },
      ]);
      expect(
        await screen.findByRole("listitem", {
          name: "lower snapshot, re-read",
        }),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("listitem", { name: "lower snapshot" }),
      ).not.toBeInTheDocument();
      expect(
        screen.queryByText("Original has changed"),
      ).not.toBeInTheDocument();
      expect(
        await within(screen.getByTestId("sandbox-query-preview")).findByTestId(
          "mock-native-query-editor",
        ),
      ).toBeInTheDocument();
      expect(onSave).not.toHaveBeenCalled();

      await save();

      expect(getSavedDraft(onSave)).toEqual({
        write: {
          id: 1,
          group_id: 1,
          table_id: PEOPLE_ID,
          attribute_remappings: {},
          query: rereadQuery,
        },
        questions: [lowerCopy, { ...upperCopy, state: "current" }],
      });
    });

    it("should list no snapshots for a sandbox that filters by a column", async () => {
      await setup({ policy: ATTRIBUTE_ONLY_POLICY });

      expect(screen.queryByTestId("sandbox-snapshots")).not.toBeInTheDocument();
    });
  });

  describe("a saved question in the edited query", () => {
    it("should copy a question picked in the notebook at once, and read the copy", async () => {
      const { onSave } = await setup({
        policy: QUERY_POLICY,
        shouldMockQuestions: true,
        copyResponse: {
          questions: [SNAPSHOT, LOWER_SNAPSHOT],
          copy_ids: { [TEST_CARD.id]: SNAPSHOT.id },
        },
      });

      const editor = await editQuery();
      const dataStep = await within(editor).findByTestId("step-data-0-0");
      await userEvent.click(await within(dataStep).findByText("People"));
      const miniPicker = await screen.findByTestId("mini-picker");
      await userEvent.click(
        await within(miniPicker).findByText("Sample Database"),
      );
      await userEvent.click(
        await within(miniPicker).findByText("Our analytics"),
      );
      await userEvent.click(
        await within(miniPicker).findByText("saved question"),
      );

      await waitFor(() => expect(getCopyBodies()).toHaveLength(1));
      expect(getCopyBodies()[0]).toEqual({
        card_ids: [TEST_CARD.id],
        snapshot_ids: [],
      });
      expect(
        await within(dataStep).findByText(TEST_CARD.name),
      ).toBeInTheDocument();
      await waitFor(() =>
        expect(
          within(editor).queryByTestId("sandbox-query-copying"),
        ).not.toBeInTheDocument(),
      );
      await done();
      await save();

      const draft = getSavedDraft(onSave);
      expect(Lib.primarySourceCardId(getWrittenQuery(draft))).toBe(SNAPSHOT.id);
      expect(draft.questions).toEqual([SNAPSHOT, LOWER_SNAPSHOT]);
      expect(getCopyBodies()).toHaveLength(1);
    });

    it("should copy a question a native query reads on Done", async () => {
      const { onSave } = await setup({
        policy: NATIVE_CARD_TAG_POLICY,
        copyResponse: {
          questions: [SNAPSHOT, LOWER_SNAPSHOT],
          copy_ids: { [TEST_CARD.id]: SNAPSHOT.id },
        },
      });

      const editor = await editQuery();
      expect(getSqlTextbox(editor)).toHaveValue(
        "SELECT * FROM {{#1-saved-question}}",
      );
      expect(getCopyBodies()).toEqual([]);
      await done();
      await save();

      expect(getCopyBodies()).toEqual([
        { card_ids: [TEST_CARD.id], snapshot_ids: [] },
      ]);
      const draft = getSavedDraft(onSave);
      expect(draft.write.query).toEqual(NATIVE_SNAPSHOT_TAG_QUERY);
      expect(draft.questions).toEqual([SNAPSHOT, LOWER_SNAPSHOT]);
    });

    it("should run the query against the copies while it shows the originals", async () => {
      await setup({ policy: SNAPSHOT_POLICY });

      const editor = await editQuery();
      const dataStep = await within(editor).findByTestId("step-data-0-0");
      expect(
        await within(dataStep).findByText(TEST_CARD.name),
      ).toBeInTheDocument();
      await addRowLimit(editor);
      const runsBefore = getRunQueries().length;
      await userEvent.click(await within(editor).findByTestId("run-button"));

      await waitFor(() =>
        expect(getRunQueries().length).toBeGreaterThan(runsBefore),
      );
      const runQuery = Lib.fromJsQuery(
        SAMPLE_PROVIDER,
        // The body of a run is a dataset query
        getRunQueries().at(-1) as DatasetQuery,
      );
      expect(Lib.primarySourceCardId(runQuery)).toBe(SNAPSHOT.id);
      expect(Lib.currentLimit(runQuery, -1)).toBe(10);
      expect(within(dataStep).getByText(TEST_CARD.name)).toBeInTheDocument();
      expect(getCopyBodies()).toEqual([]);
    });

    it("should preview a notebook step against the copies", async () => {
      await setup({ policy: SNAPSHOT_POLICY });

      const editor = await editQuery();
      const dataStep = await within(editor).findByTestId("step-data-0-0");
      await within(dataStep).findByText(TEST_CARD.name);
      await userEvent.click(
        within(dataStep).getByTestId("step-preview-button"),
      );

      await waitFor(() => expect(getRunQueries()).toHaveLength(1));
      const runQuery = Lib.fromJsQuery(
        SAMPLE_PROVIDER,
        // The body of a run is a dataset query
        getRunQueries()[0] as DatasetQuery,
      );
      expect(Lib.primarySourceCardId(runQuery)).toBe(SNAPSHOT.id);
    });

    it("should show and convert to the SQL of the copies", async () => {
      await setup({ policy: SNAPSHOT_POLICY });

      const editor = await editQuery();
      await within(editor).findByTestId("step-data-0-0");
      await userEvent.click(
        within(editor).getByRole("button", { name: "View SQL" }),
      );
      const convert = await within(editor).findByRole("button", {
        name: "Convert this question to SQL",
      });
      await waitFor(() => expect(convert).toBeEnabled());

      expect(getCompiledQueries().map(Lib.primarySourceCardId)).toEqual([
        SNAPSHOT.id,
      ]);
    });

    it("should keep the editor open when a question cannot be copied", async () => {
      await setup({
        policy: NATIVE_CARD_TAG_POLICY,
        copyError: "Question 1 does not exist.",
      });

      const editor = await editQuery();
      await userEvent.click(screen.getByRole("button", { name: "Done" }));

      expect(
        await within(editor).findByText("Question 1 does not exist."),
      ).toBeInTheDocument();
    });
  });

  describe("matching the target of an existing policy", () => {
    beforeAll(() => {
      mockSettings({
        "token-features": createMockTokenFeatures({ sandboxes: true }),
      });
      setupEnterpriseOnlyPlugin("sandboxes");
    });

    it.each<[string, ParameterTarget]>([
      [
        "without dimension or field ref options",
        ["dimension", ["field", PRODUCTS.CATEGORY, null]],
      ],
      [
        "with dimension options",
        [
          "dimension",
          ["field", PRODUCTS.CATEGORY, null],
          { "stage-number": 0 },
        ],
      ],
      [
        "with field ref options",
        [
          "dimension",
          ["field", PRODUCTS.CATEGORY, { "base-type": "type/Text" }],
          { "stage-number": 0 },
        ],
      ],
    ])("selects the column of a target %s", async (_name, target) => {
      await setupRoute({ target });

      const modal = await screen.findByRole("dialog", {
        name: "Configure row and column security for this table",
      });
      const columnButton = await within(modal).findByRole("button", {
        name: "Category",
      });
      expect(
        within(modal).getByText("attr_cat", { selector: "span" }),
      ).toBeInTheDocument();

      await userEvent.click(columnButton);
      expect(
        await within(modal).findByRole("option", { name: "Category" }),
      ).toHaveAttribute("aria-selected", "true");
      expect(
        within(modal).getByRole("option", { name: "Title" }),
      ).toHaveAttribute("aria-selected", "false");
    });
  });
});
