import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  getLastCheckReplaceSourceRequest,
  getLastReplaceSourceRequest,
  setupCardEndpoints,
  setupCheckReplaceSourceEndpoint,
  setupCollectionByIdEndpoint,
  setupCollectionItemsEndpoint,
  setupCollectionsEndpoints,
  setupDatabasesEndpoints,
  setupListGraphNodeDependentsEndpoint,
  setupRecentViewsAndSelectionsEndpoints,
  setupReplaceSourceEndpoint,
  setupSearchEndpoints,
  setupTableEndpoints,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import {
  act,
  cleanup,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { SEARCH_DEBOUNCE_MS } from "metabase/common/components/Pickers/EntityPicker/constants";
import type {
  DependencyNode,
  SourceReplacementCheckInfo,
  SourceReplacementErrorType,
} from "metabase-types/api";
import {
  createMockCard,
  createMockCardDependencyNode,
  createMockCardDependencyNodeData,
  createMockCheckReplaceSourceInfo,
  createMockCollection,
  createMockCollectionItem,
  createMockDatabase,
  createMockReplaceSourceColumnInfo,
  createMockSearchResult,
  createMockTable,
  createMockUser,
} from "metabase-types/api/mocks";

import { SourceReplacementModal } from "./SourceReplacementModal";

const DATABASE = createMockDatabase({ id: 2, name: "Writable Postgres12" });
const ROOT_COLLECTION = createMockCollection({
  id: "root",
  name: "Our analytics",
});
const PERSONAL_COLLECTION = createMockCollection({
  id: 1,
  name: "Bobby Tables's Personal Collection",
  is_personal: true,
  personal_owner_id: 1,
});

const SOURCE_TABLE = createReplacementTable(10, "Source Table");
const COMPATIBLE_TARGET = createReplacementTable(11, "Compatible Target");
const TARGET_EXTRA_COLUMNS = createReplacementTable(12, "Target Extra Columns");
const TARGET_TYPE_MISMATCH = createReplacementTable(13, "Target Type Mismatch");
const TARGET_MISSING_COLUMN = createReplacementTable(
  14,
  "Target Missing Column",
);
const TARGET_TABLES = [
  COMPATIBLE_TARGET,
  TARGET_EXTRA_COLUMNS,
  TARGET_TYPE_MISMATCH,
  TARGET_MISSING_COLUMN,
];
const QUESTION_ON_SOURCE = createMockCard({
  id: 20,
  name: "Question on source",
  database_id: DATABASE.id,
  collection: ROOT_COLLECTION,
});

const ID_COLUMN = createMockReplaceSourceColumnInfo({
  name: "id",
  display_name: "ID",
  base_type: "type/Integer",
  effective_type: "type/Integer",
});
const NAME_COLUMN = createMockReplaceSourceColumnInfo({
  name: "name",
  display_name: "Name",
});
const AMOUNT_COLUMN = createMockReplaceSourceColumnInfo({
  name: "amount",
  display_name: "Amount",
  base_type: "type/Decimal",
  effective_type: "type/Decimal",
});
const TEXT_AMOUNT_COLUMN = createMockReplaceSourceColumnInfo({
  name: "amount",
  display_name: "Amount",
});
const EXTRA_COLUMN = createMockReplaceSourceColumnInfo({
  name: "extra_field",
  display_name: "Extra Field",
});

// What POST /api/ee/replacement/check-replace-source returns for each target
// when the source table is `SOURCE_TABLE`.
const CHECK_INFO_BY_TARGET_KEY: Record<string, SourceReplacementCheckInfo> = {
  [`table:${COMPATIBLE_TARGET.id}`]: createMockCheckReplaceSourceInfo({
    success: true,
    column_mappings: [
      { source: ID_COLUMN, target: ID_COLUMN },
      { source: NAME_COLUMN, target: NAME_COLUMN },
      { source: AMOUNT_COLUMN, target: AMOUNT_COLUMN },
    ],
  }),
  [`table:${TARGET_EXTRA_COLUMNS.id}`]: createMockCheckReplaceSourceInfo({
    success: true,
    column_mappings: [
      { source: ID_COLUMN, target: ID_COLUMN },
      { source: NAME_COLUMN, target: NAME_COLUMN },
      { source: AMOUNT_COLUMN, target: AMOUNT_COLUMN },
      { target: EXTRA_COLUMN },
    ],
  }),
  [`table:${TARGET_TYPE_MISMATCH.id}`]: createMockCheckReplaceSourceInfo({
    success: false,
    column_mappings: [
      { source: ID_COLUMN, target: ID_COLUMN },
      { source: NAME_COLUMN, target: NAME_COLUMN },
      {
        source: AMOUNT_COLUMN,
        target: TEXT_AMOUNT_COLUMN,
        errors: ["column-type-mismatch"],
      },
    ],
  }),
  [`table:${TARGET_MISSING_COLUMN.id}`]: createMockCheckReplaceSourceInfo({
    success: false,
    column_mappings: [
      { source: ID_COLUMN, target: ID_COLUMN },
      { source: NAME_COLUMN, target: NAME_COLUMN },
      { source: AMOUNT_COLUMN },
    ],
  }),
  [`card:${QUESTION_ON_SOURCE.id}`]: createMockCheckReplaceSourceInfo({
    success: false,
    errors: ["cycle-detected"],
    column_mappings: [
      { source: ID_COLUMN, target: ID_COLUMN },
      { source: NAME_COLUMN, target: NAME_COLUMN },
      { source: AMOUNT_COLUMN, target: AMOUNT_COLUMN },
    ],
  }),
};

const DEPENDENTS = [
  createDependentQuestion(30, "Q1 plain"),
  createDependentQuestion(31, "Q2 filtered"),
  createDependentQuestion(32, "Q3 count"),
];

function createReplacementTable(id: number, displayName: string) {
  return createMockTable({
    id,
    db_id: DATABASE.id,
    db: DATABASE,
    schema: "public",
    name: displayName.toLowerCase().replace(/ /g, "_"),
    display_name: displayName,
  });
}

function createDependentQuestion(id: number, name: string) {
  return createMockCardDependencyNode({
    id,
    data: createMockCardDependencyNodeData({ name, type: "question" }),
  });
}

type SetupOpts = {
  dependents?: DependencyNode[];
  sourceErrors?: SourceReplacementErrorType[];
};

function setup({ dependents = DEPENDENTS, sourceErrors = [] }: SetupOpts = {}) {
  setupDatabasesEndpoints([DATABASE]);
  setupCollectionsEndpoints({
    collections: [ROOT_COLLECTION, PERSONAL_COLLECTION],
  });
  setupCollectionByIdEndpoint({ collections: [PERSONAL_COLLECTION] });
  setupCollectionItemsEndpoint({
    collection: PERSONAL_COLLECTION,
    collectionItems: [],
  });
  setupCollectionItemsEndpoint({
    collection: ROOT_COLLECTION,
    collectionItems: [
      createMockCollectionItem({
        id: QUESTION_ON_SOURCE.id,
        model: "card",
        name: QUESTION_ON_SOURCE.name,
        database_id: DATABASE.id,
      }),
    ],
  });
  setupRecentViewsAndSelectionsEndpoints([], ["selections"]);
  [SOURCE_TABLE, ...TARGET_TABLES].forEach((table) =>
    setupTableEndpoints(table),
  );
  setupCardEndpoints(QUESTION_ON_SOURCE);
  setupSearchEndpoints(
    TARGET_TABLES.map((table) =>
      createMockSearchResult({
        id: table.id,
        model: "table",
        name: table.display_name,
        table_id: Number(table.id),
        table_schema: "public",
        database_id: DATABASE.id,
        database_name: DATABASE.name,
        collection: ROOT_COLLECTION,
      }),
    ),
  );

  setupListGraphNodeDependentsEndpoint(dependents);
  setupCheckReplaceSourceEndpoint((request) => {
    const isSource =
      request.source_entity_id === SOURCE_TABLE.id &&
      request.source_entity_type === "table";
    const checkInfo =
      CHECK_INFO_BY_TARGET_KEY[
        `${request.target_entity_type}:${request.target_entity_id}`
      ];
    if (!isSource || checkInfo == null) {
      return undefined;
    }
    if (sourceErrors.length === 0) {
      return checkInfo;
    }
    return {
      ...checkInfo,
      success: false,
      errors: [...(checkInfo.errors ?? []), ...sourceErrors],
    };
  });
  setupReplaceSourceEndpoint();
  mockGetBoundingClientRect();

  const onClose = jest.fn<void, []>();
  renderWithProviders(
    <SourceReplacementModal
      opened
      initialSource={{ id: Number(SOURCE_TABLE.id), type: "table" }}
      triggeredFrom="table_list"
      onClose={onClose}
    />,
    {
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: true }),
      }),
    },
  );

  return { onClose };
}

async function getModal() {
  const modal = await screen.findByRole("dialog");
  // the sidebar shows the initial source
  expect(await within(modal).findByText("Source Table")).toBeInTheDocument();
  return modal;
}

async function openTargetPicker(
  modal: HTMLElement,
  user: Pick<typeof userEvent, "click"> = userEvent,
) {
  await user.click(
    within(modal).getByRole("button", {
      name: /Pick a table, model, or saved question/,
    }),
  );
  const picker = await screen.findByTestId("entity-picker-modal");
  // the picker opens the database list when it loads, which would replace
  // search results or a browsed collection that came first
  expect(
    await within(
      await within(picker).findByTestId("item-picker-level-1"),
    ).findByText(DATABASE.name),
  ).toBeInTheDocument();
  return picker;
}

async function waitForPickerToClose() {
  await waitFor(() => {
    expect(screen.queryByTestId("entity-picker-modal")).not.toBeInTheDocument();
  });
}

async function pickTarget(
  modal: HTMLElement,
  name: string,
  {
    user = userEvent,
    afterTyping,
    verifySearch = false,
  }: {
    user?: Pick<typeof userEvent, "click" | "type">;
    afterTyping?: () => Promise<void>;
    verifySearch?: boolean;
  } = {},
) {
  const picker = await openTargetPicker(modal, user);
  await user.type(await within(picker).findByPlaceholderText("Search…"), name);
  if (afterTyping) {
    await afterTyping();
  }
  if (verifySearch) {
    await waitFor(() => {
      const call = fetchMock.callHistory.lastCall("path:/api/search");
      expect(call?.request?.method).toBe("GET");
      const params = call ? new URL(call.url).searchParams : undefined;
      expect(params?.get("q")).toBe(name);
      expect(params && Object.fromEntries(params)).toEqual({
        q: name,
        models: "table",
        context: "entity-picker",
        limit: "50",
        calculate_available_models: "true",
      });
      expect(params?.getAll("models")).toEqual(["table"]);
    });
  }
  const result = await within(picker).findByTestId("result-item");
  const option = within(result).getByText(name);
  if (verifySearch) {
    expect(option).toBeVisible();
  }
  await user.click(option);
  await waitForPickerToClose();
}

function getReplaceButton(modal: HTMLElement) {
  return within(modal).getByRole("button", { name: /^Replace data source/ });
}

function getDependentsRequestParams() {
  return fetchMock.callHistory
    .calls("path:/api/ee/dependencies/graph/dependents")
    .map((call) => {
      const params = new URL(call.url).searchParams;
      return { id: params.get("id"), type: params.get("type") };
    });
}

function getRequestedDependentTypes() {
  return fetchMock.callHistory
    .calls("path:/api/ee/dependencies/graph/dependents")
    .map((call) => new URL(call.url).searchParams.getAll("dependent-types"));
}

describe("SourceReplacementModal", () => {
  it("does not count saved tests or test fixtures as items to replace", async () => {
    setup({ dependents: [] });
    const modal = await getModal();
    await pickTarget(modal, "Compatible Target");
    await within(modal).findByText(
      "Nothing uses this data source, so there's nothing to replace.",
    );

    const [dependentTypes] = getRequestedDependentTypes();
    expect(dependentTypes).toEqual(
      expect.arrayContaining(["card", "segment", "measure", "transform"]),
    );
    expect(dependentTypes).not.toEqual(expect.arrayContaining(["card-test"]));
    expect(dependentTypes).not.toEqual(
      expect.arrayContaining(["test-fixture"]),
    );
  });

  it("blocks the replacement when nothing uses the source table", async () => {
    setup({ dependents: [] });
    const modal = await getModal();
    await pickTarget(modal, "Compatible Target");

    expect(
      await within(modal).findByText(
        "Nothing uses this data source, so there's nothing to replace.",
      ),
    ).toBeInTheDocument();
    expect(getReplaceButton(modal)).toBeDisabled();
    expect(getDependentsRequestParams()).toEqual([
      { id: String(SOURCE_TABLE.id), type: "table" },
    ]);
  });

  it("blocks the replacement when a target column has a different type", async () => {
    jest.useFakeTimers();
    try {
      const user = userEvent.setup({ advanceTimers: jest.advanceTimersByTime });
      setup();
      const modal = await getModal();
      await pickTarget(modal, "Target Type Mismatch", {
        verifySearch: true,
        user,
        afterTyping: async () => {
          await act(async () => {
            await jest.advanceTimersByTimeAsync(SEARCH_DEBOUNCE_MS - 1);
          });
          expect(fetchMock.callHistory.calls("path:/api/search")).toHaveLength(
            0,
          );
          await act(async () => {
            await jest.advanceTimersByTimeAsync(1);
            await fetchMock.callHistory.flush(true);
          });
        },
      });
      await waitFor(() => {
        expect(getLastCheckReplaceSourceRequest()).toEqual({
          source_entity_id: SOURCE_TABLE.id,
          source_entity_type: "table",
          target_entity_id: TARGET_TYPE_MISMATCH.id,
          target_entity_type: "table",
        });
      });

      expect(
        await within(modal).findByRole("tab", { name: "Column comparison" }),
      ).toBeInTheDocument();
      expect(
        await within(modal).findByText(
          "This column has a different data type than the original column.",
        ),
      ).toBeInTheDocument();
      expect(getReplaceButton(modal)).toBeDisabled();
      expect(getLastCheckReplaceSourceRequest()).toEqual({
        source_entity_id: SOURCE_TABLE.id,
        source_entity_type: "table",
        target_entity_id: TARGET_TYPE_MISMATCH.id,
        target_entity_type: "table",
      });
    } finally {
      try {
        cleanup();
        await jest.runOnlyPendingTimersAsync();
      } finally {
        jest.useRealTimers();
      }
    }
  });

  it("blocks the replacement when the target misses a column", async () => {
    setup();
    const modal = await getModal();
    await pickTarget(modal, "Target Missing Column");

    expect(
      await within(modal).findByRole("tab", { name: "Column comparison" }),
    ).toBeInTheDocument();
    expect(
      await within(modal).findByText("This data source isn't compatible."),
    ).toBeInTheDocument();
    expect(getReplaceButton(modal)).toBeDisabled();
    expect(getLastCheckReplaceSourceRequest()).toMatchObject({
      target_entity_id: TARGET_MISSING_COLUMN.id,
      target_entity_type: "table",
    });
  });

  it("blocks the replacement when the target is based on the source", async () => {
    setup();
    const modal = await getModal();
    const picker = await openTargetPicker(modal);
    await userEvent.click(await within(picker).findByText("Our analytics"));
    await userEvent.click(
      await within(picker).findByText("Question on source"),
    );
    await waitForPickerToClose();

    expect(
      await within(modal).findByText(
        "The replacement data source can't be based on the original data source.",
      ),
    ).toBeInTheDocument();
    expect(getReplaceButton(modal)).toBeDisabled();
    expect(getLastCheckReplaceSourceRequest()).toEqual({
      source_entity_id: SOURCE_TABLE.id,
      source_entity_type: "table",
      target_entity_id: QUESTION_ON_SOURCE.id,
      target_entity_type: "card",
    });
  });

  it.each([
    {
      name: "the source table has a sandbox policy",
      error: "affects-gtap-policies" as const,
      message:
        "This table has row or column security policies that block this replacement.",
    },
    {
      name: "another table has a foreign key to the source table",
      error: "incompatible-implicit-joins" as const,
      message:
        "The original table can't be referenced by a foreign key by another table.",
    },
  ])("blocks the replacement when $name", async ({ error, message }) => {
    setup({ sourceErrors: [error] });
    const modal = await getModal();
    await pickTarget(modal, "Compatible Target");

    expect(await within(modal).findByText(message)).toBeInTheDocument();
    expect(getReplaceButton(modal)).toBeDisabled();
  });

  it("replaces the source with a target that has extra columns", async () => {
    const { onClose } = setup();
    const modal = await getModal();
    await pickTarget(modal, "Target Extra Columns");

    expect(
      await within(modal).findByRole("tab", { name: "Column comparison" }),
    ).toBeInTheDocument();
    expect(await within(modal).findByText("extra_field")).toBeInTheDocument();
    await userEvent.click(
      await within(modal).findByRole("tab", {
        name: "3 items will be changed",
      }),
    );
    expect(await within(modal).findByText("Q2 filtered")).toBeInTheDocument();
    expect(getDependentsRequestParams()).toEqual([
      { id: String(SOURCE_TABLE.id), type: "table" },
    ]);

    await userEvent.click(
      within(modal).getByRole("button", {
        name: "Replace data source in 3 items",
      }),
    );
    const confirmation = await screen.findByRole("dialog", {
      name: "Really replace the data sources in these 3 items?",
    });
    expect(onClose).not.toHaveBeenCalled();
    await userEvent.click(
      within(confirmation).getByRole("button", {
        name: "Replace data source in 3 items",
      }),
    );

    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(
      fetchMock.callHistory.calls("path:/api/ee/replacement/replace-source"),
    ).toHaveLength(1);
    expect(getLastReplaceSourceRequest()).toEqual({
      source_entity_id: SOURCE_TABLE.id,
      source_entity_type: "table",
      target_entity_id: TARGET_EXTRA_COLUMNS.id,
      target_entity_type: "table",
    });
  });
});
