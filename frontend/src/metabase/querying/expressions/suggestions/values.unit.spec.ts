import { createMockMetadata } from "__support__/metadata";
import * as Lib from "metabase-lib";
import {
  SAMPLE_PROVIDER,
  createMetadataProvider,
} from "metabase-lib/test-helpers";
import {
  createMockDatabase,
  createMockField,
  createMockTable,
} from "metabase-types/api/mocks";
import { ORDERS_ID } from "metabase-types/api/mocks/presets";

import { columnsForExpressionMode } from "../mode";

import { complete } from "./__support__";
import { type GetColumnValues, suggestColumnValues } from "./values";

type SetupOpts = {
  values?: string[];
  query?: Lib.Query;
  expressionMode?: Lib.ExpressionMode;
};

function setup({
  values = ["Doohickey", "Gadget", "Gizmo", "Widget"],
  query = Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [{ source: { type: "table", id: ORDERS_ID } }],
  }),
  expressionMode = "filter",
}: SetupOpts = {}) {
  const stageIndex = 0;
  const getColumnValues = jest.fn<
    ReturnType<GetColumnValues>,
    Parameters<GetColumnValues>
  >(async () => values);
  const suggestions = suggestColumnValues({
    query,
    stageIndex,
    expressionMode,
    availableColumns: columnsForExpressionMode({
      query,
      stageIndex,
      expressionMode,
    }),
    getColumnValues,
  });

  async function getResult(doc: string) {
    return complete(suggestions?.source ?? null, doc);
  }
  async function getLabels(doc: string) {
    return (await getResult(doc))?.options.map((option) => option.label);
  }
  function getRequests() {
    return getColumnValues.mock.calls.map(([column, search]) => ({
      column: Lib.displayInfo(query, stageIndex, column).longDisplayName,
      search,
    }));
  }
  return { getResult, getLabels, getRequests };
}

/** Joins whose names make `[A.B.C]` spell both `A → B.C` and `A.B → C`. */
function createDottedJoinsQuery() {
  const createTextTable = (id: number, fieldName: string) =>
    createMockTable({
      id,
      fields: [
        createMockField({ id: id * 10, table_id: id, name: "ID" }),
        createMockField({
          id: id * 10 + 1,
          table_id: id,
          name: fieldName,
          display_name: fieldName,
          base_type: "type/Text",
          effective_type: "type/Text",
        }),
      ],
    });
  const createForeignKey = (id: number, displayName: string, target: number) =>
    createMockField({
      id,
      table_id: 1,
      display_name: displayName,
      base_type: "type/Integer",
      semantic_type: "type/FK",
      fk_target_field_id: target,
    });
  const database = createMockDatabase({
    tables: [
      createMockTable({
        id: 1,
        fields: [
          createMockField({ id: 10, table_id: 1, name: "ID" }),
          createForeignKey(11, "A ID", 20),
          createForeignKey(12, "A.B ID", 30),
        ],
      }),
      createTextTable(2, "B.C"),
      createTextTable(3, "C"),
    ],
  });
  const provider = createMetadataProvider({
    databaseId: database.id,
    metadata: createMockMetadata({ databases: [database] }),
  });
  return Lib.createTestQuery(provider, {
    stages: [{ source: { type: "table", id: 1 } }],
  });
}

describe("suggestColumnValues", () => {
  it("should offer the values of the compared column after an equality", async () => {
    const { getResult, getRequests } = setup();

    const result = await getResult("[Product → Category] = |");

    expect(getRequests()).toEqual([
      { column: "Product → Category", search: "" },
    ]);
    expect(result).toMatchObject({ from: 23, to: 23, filter: false });
    expect(result?.options.map((option) => option.label)).toEqual([
      '"Doohickey"',
      '"Gadget"',
      '"Gizmo"',
      '"Widget"',
    ]);
    expect(result?.options[0]).toMatchObject({
      displayLabel: "Doohickey",
      icon: "string",
      heading: "Values of Category",
    });
    expect(result?.options[1]).toMatchObject({ heading: undefined });
  });

  it("should replace a closed text, keep its quote and highlight the typed prefix", async () => {
    const { getResult, getRequests } = setup({ values: ["Gizmo"] });

    const result = await getResult("[Product → Category] != 'Gi|'");

    expect(getRequests()).toEqual([
      { column: "Product → Category", search: "Gi" },
    ]);
    expect(result).toMatchObject({ from: 24, to: 28 });
    expect(result?.options[0]).toMatchObject({
      label: "'Gizmo'",
      matches: [[0, 1]],
    });
  });

  it.each([
    [
      "a text followed by a condition",
      '[Product → Category] = "Gi|zmo" and [Total] > 1',
      '"Gizmo"',
    ],
    [
      "a text followed by a comma",
      'in([Product → Category], "Gi|zmo", "Widget")',
      '"Gizmo"',
    ],
    [
      "an unclosed text, up to the cursor",
      '[Product → Category] = "Gi| and [Total] > 1',
      '"Gi',
    ],
    [
      "an unclosed text before the opening quote of a later value, up to the cursor",
      '[Product → Category] = "Gi| and [Product → Category] = "Widget"',
      '"Gi',
    ],
    [
      "an unclosed text before the opening quote of a later value and a space, up to the cursor",
      '[Product → Category] = "Gi| and [Product → Category] = " Widget"',
      '"Gi',
    ],
  ])("should replace %s", async (_, doc, replacedText) => {
    const { getResult } = setup({ values: ["Gizmo"] });

    const result = await getResult(doc);

    expect(doc.replace("|", "").slice(result?.from, result?.to)).toBe(
      replacedText,
    );
  });

  it("should quote a typed word and escape quotes in values", async () => {
    const { getResult, getRequests } = setup({ values: ['Say "hi"'] });

    const result = await getResult("contains([User → City], Sa|)");

    expect(getRequests()).toEqual([{ column: "User → City", search: "Sa" }]);
    expect(result).toMatchObject({ from: 24, to: 26 });
    expect(result?.options[0].label).toBe('"Say \\"hi\\""');
  });

  it("should skip values that would read back as a different text", async () => {
    const { getLabels } = setup({ values: ["C:\\temp", "A\\", "Gizmo"] });

    expect(await getLabels('[Product → Category] = "|"')).toEqual(['"Gizmo"']);
    expect(await getLabels("[Product → Category] = '|'")).toEqual(["'Gizmo'"]);
  });

  it.each([
    ['in([Product → Category], "Gizmo", "|")', "Product → Category", ""],
    ['notIn([Product → Category], "Gi|")', "Product → Category", "Gi"],
    ['startsWith([Product → Category], "|")', "Product → Category", ""],
    ["contains([User → City], Sa|)", "User → City", "Sa"],
    ['[Total] > 1 and ([User → Source] = "|")', "User → Source", ""],
  ])("should offer values in %s", async (doc, column, search) => {
    const { getResult, getRequests } = setup();

    expect(await getResult(doc)).not.toBeNull();
    expect(getRequests()).toEqual([{ column, search }]);
  });

  it.each([
    ["after the closing quote", '[Product → Category] = "Gizmo"|'],
    ['right after "="', "[Product → Category] =|"],
    ["before another value", '[Product → Category] = |"Gizmo"'],
    ["after another token", "[Product → Category] = lower(|"],
    ["in the flags of contains", 'contains([User → City], "Sa", "|")'],
    ["for the first argument", 'contains("|", [User → City])'],
    ["for a function without values", 'concat([User → City], "|")'],
    ["for an expression operand", '[Total] + [Product → Category] = "|"'],
    ["for an unknown column", '[Nope] = "|"'],
    ["for a column without text values", "[Total] = |"],
  ])("should offer nothing %s", async (_, doc) => {
    const { getResult, getRequests } = setup();

    expect(await getResult(doc)).toBeNull();
    expect(getRequests()).toEqual([]);
  });

  it("should offer nothing for a name that more than one column has with any separator", async () => {
    const { getResult, getRequests } = setup({
      query: createDottedJoinsQuery(),
    });

    expect(await getResult('[A.B.C] = "|"')).toBeNull();
    expect(getRequests()).toEqual([]);

    expect(await getResult('[A → B.C] = "|"')).not.toBeNull();
    expect(getRequests()).toEqual([{ column: "A → B.C", search: "" }]);
  });

  it.each<[Lib.ExpressionMode, string, string]>([
    ["expression", "case([Product → Category] = '|', 1, 0)", "''"],
    ["expression", 'if(contains([Product → Category], "|"), 1, 0)', '""'],
    ["aggregation", "CountIf([Product → Category] = '|')", "''"],
    [
      "aggregation",
      'SumIf([Total], [Total] > 1 and [Product → Category] != "|")',
      '""',
    ],
  ])(
    "should offer values in a comparison in %s mode: %s",
    async (expressionMode, doc, replacedText) => {
      const { getResult, getRequests } = setup({ expressionMode });

      const result = await getResult(doc);

      expect(getRequests()).toEqual([
        { column: "Product → Category", search: "" },
      ]);
      expect(doc.replace("|", "").slice(result?.from, result?.to)).toBe(
        replacedText,
      );
    },
  );

  it.each<[Lib.ExpressionMode, string]>([
    ["expression", "case([Product → Category] = 'Gizmo', '|', 'Other')"],
    ["expression", "case([Product → Category] = 'Gizmo', 'G', '|')"],
    ["expression", 'replace([Product → Category], "|", "x")'],
    ["aggregation", 'CountIf(contains("|", [Product → Category]))'],
  ])(
    "should offer nothing for a text that the formula doesn't compare in %s mode: %s",
    async (expressionMode, doc) => {
      const { getResult, getRequests } = setup({ expressionMode });

      expect(await getResult(doc)).toBeNull();
      expect(getRequests()).toEqual([]);
    },
  );

  it("should offer nothing when no value matches", async () => {
    const { getResult } = setup({ values: [] });
    expect(await getResult('[Product → Category] = "x|"')).toBeNull();
  });
});
