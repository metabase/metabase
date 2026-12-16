import type { TableSummary } from "metabase-types/api";
import {
  createMockCollection,
  createMockTable,
} from "metabase-types/api/mocks";

import type { DatabaseNode, RootNode, SchemaNode, TableNode } from "../types";
import { toKey } from "../utils";

import type { RollupState, TableListState } from "./types";
import {
  getRollupStates,
  getTableOwner,
  groupTablesByNodeKey,
  needsTableList,
} from "./utils";

const DATABASE_ID = 1;

function summary(opts: Partial<TableSummary> & { id: number }): TableSummary {
  return {
    db_id: DATABASE_ID,
    schema: "public",
    owner_user_id: null,
    owner_email: null,
    data_layer: "internal",
    estimated_row_count: null,
    collection: null,
    ...opts,
  };
}

function tableNode(table: TableSummary): TableNode {
  return {
    type: "table",
    label: `Table ${table.id}`,
    key: toKey({
      databaseId: table.db_id,
      schemaName: table.schema,
      tableId: table.id,
    }),
    value: {
      databaseId: table.db_id,
      schemaName: table.schema,
      tableId: table.id,
    },
    children: [],
    table: createMockTable(table),
  };
}

function schemaNode(
  schemaName: string,
  tables: TableSummary[] | "not loaded",
): SchemaNode {
  return {
    type: "schema",
    label: schemaName,
    key: toKey({ databaseId: DATABASE_ID, schemaName }),
    value: { databaseId: DATABASE_ID, schemaName },
    children: tables === "not loaded" ? [] : tables.map(tableNode),
    loaded: tables !== "not loaded",
  };
}

function databaseNode(schemas: SchemaNode[] | "not loaded"): DatabaseNode {
  return {
    type: "database",
    label: "Database",
    key: toKey({ databaseId: DATABASE_ID }),
    value: { databaseId: DATABASE_ID },
    children: schemas === "not loaded" ? [] : schemas,
    loaded: schemas !== "not loaded",
  };
}

function rootNode(databases: DatabaseNode[]): RootNode {
  return {
    type: "root",
    key: "root",
    label: "",
    value: {},
    children: databases,
  };
}

const loadedList = (tables: TableSummary[]): TableListState => ({
  status: "loaded",
  tablesByNodeKey: groupTablesByNodeKey(tables),
});

const DATABASE_KEY = toKey({ databaseId: DATABASE_ID });
const schemaKey = (schemaName: string) =>
  toKey({ databaseId: DATABASE_ID, schemaName });

function getTableCount(state: RollupState | undefined) {
  return state?.status === "loaded" ? state.rollup.tableCount : state?.status;
}

function getStates(tree: RootNode, list: TableListState) {
  return getRollupStates(tree, list, () => null);
}

describe("getRollupStates", () => {
  const listed = [
    summary({ id: 1, schema: "public" }),
    summary({ id: 2, schema: "public" }),
    summary({ id: 3, schema: "public" }),
    summary({ id: 4, schema: "other" }),
  ];

  it("takes a row that isn't expanded from the table list", () => {
    const states = getStates(
      rootNode([databaseNode("not loaded")]),
      loadedList(listed),
    );

    expect(getTableCount(states.get(DATABASE_KEY))).toBe(4);
  });

  it("prefers the tables in the tree, so a row agrees with the rows below it", () => {
    const states = getStates(
      rootNode([
        databaseNode([
          schemaNode("public", [summary({ id: 1, schema: "public" })]),
          schemaNode("other", "not loaded"),
        ]),
      ]),
      loadedList(listed),
    );

    expect(getTableCount(states.get(schemaKey("public")))).toBe(1);
    expect(getTableCount(states.get(schemaKey("other")))).toBe(1);
    expect(getTableCount(states.get(DATABASE_KEY))).toBe(2);
  });

  it("treats an expanded schema without tables as empty, whatever the list says", () => {
    const states = getStates(
      rootNode([databaseNode([schemaNode("public", [])])]),
      loadedList(listed),
    );

    expect(getTableCount(states.get(schemaKey("public")))).toBe(0);
  });

  it("is loading while the list loads, for rows that need it", () => {
    const states = getStates(
      rootNode([
        databaseNode([
          schemaNode("public", [summary({ id: 1, schema: "public" })]),
          schemaNode("other", "not loaded"),
        ]),
      ]),
      { status: "loading" },
    );

    expect(getTableCount(states.get(schemaKey("public")))).toBe(1);
    expect(getTableCount(states.get(schemaKey("other")))).toBe("loading");
    expect(getTableCount(states.get(DATABASE_KEY))).toBe("loading");
  });

  it("is unavailable when the list fails, rather than a total of the expanded schemas only", () => {
    const states = getStates(
      rootNode([
        databaseNode([
          schemaNode("public", [summary({ id: 1, schema: "public" })]),
          schemaNode("other", "not loaded"),
        ]),
      ]),
      { status: "unavailable" },
    );

    expect(getTableCount(states.get(schemaKey("public")))).toBe(1);
    expect(getTableCount(states.get(schemaKey("other")))).toBe("unavailable");
    expect(getTableCount(states.get(DATABASE_KEY))).toBe("unavailable");
  });

  it("summarizes owners, layers, row counts and publishing", () => {
    const tables = [
      summary({
        id: 1,
        owner_user_id: 7,
        data_layer: "final",
        estimated_row_count: 1000,
        collection: createMockCollection(),
      }),
      summary({ id: 2, owner_user_id: 7, data_layer: "final" }),
      summary({ id: 3, owner_email: "x@example.com", data_layer: "hidden" }),
    ];
    const states = getRollupStates(
      rootNode([databaseNode("not loaded")]),
      loadedList(tables),
      (table) => getTableOwner(table, new Map([[7, "Ada"]])),
    );

    const state = states.get(DATABASE_KEY);
    expect(state).toEqual({
      status: "loaded",
      rollup: {
        tableCount: 3,
        ownerCounts: {
          owners: [
            { key: "user:7", name: "Ada", itemCount: 2 },
            { key: "email:x@example.com", name: "x@example.com", itemCount: 1 },
          ],
          unownedCount: 0,
        },
        layerCounts: { hidden: 1, internal: 0, final: 2 },
        rowCount: 1000,
        rowCountTableCount: 1,
        publishedCount: 1,
      },
    });
  });

  it("has no row count when no table reports one", () => {
    const states = getStates(
      rootNode([databaseNode("not loaded")]),
      loadedList([summary({ id: 1 })]),
    );

    const state = states.get(DATABASE_KEY);
    expect(state?.status === "loaded" && state.rollup.rowCount).toBeNull();
  });
});

describe("needsTableList", () => {
  it("needs the list while a database or schema hasn't loaded its children", () => {
    expect(needsTableList(rootNode([databaseNode("not loaded")]))).toBe(true);
    expect(
      needsTableList(
        rootNode([databaseNode([schemaNode("public", "not loaded")])]),
      ),
    ).toBe(true);
  });

  it("doesn't need the list when every row has its tables, as in search results", () => {
    const searchResult = rootNode([
      {
        ...databaseNode([
          { ...schemaNode("public", [summary({ id: 1 })]), loaded: undefined },
        ]),
        loaded: undefined,
      },
    ]);

    expect(needsTableList(searchResult)).toBe(false);
  });
});

describe("getTableOwner", () => {
  const ownerNameById = new Map([[7, "Ada"]]);

  it("names a user owner by the user list", () => {
    expect(
      getTableOwner(
        { owner_user_id: 7, owner_email: "ada@example.com" },
        ownerNameById,
      ),
    ).toEqual({ key: "user:7", name: "Ada" });
  });

  it("falls back to the email when the user list lacks the owner", () => {
    expect(
      getTableOwner(
        { owner_user_id: 99, owner_email: "gone@example.com" },
        ownerNameById,
      ),
    ).toEqual({ key: "email:gone@example.com", name: "gone@example.com" });
  });

  it("has no owner, rather than a bare user id, when neither is known", () => {
    expect(
      getTableOwner({ owner_user_id: 99, owner_email: null }, ownerNameById),
    ).toBeNull();
  });
});
