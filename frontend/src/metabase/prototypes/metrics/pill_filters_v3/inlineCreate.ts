import {
  skipToken,
  useCreateMeasureMutation,
  useLazyGetTableQueryMetadataQuery,
  useListDatabasesQuery,
  useListTablesQuery,
  useUpdateMeasureMutation,
} from "metabase/api";
import { selectMetadataProvider } from "metabase/metadata-store";
import { useStore } from "metabase/redux";
import * as Lib from "metabase-lib";
import type { DatasetQuery } from "metabase-types/api";

import { type BarItem, DRAFT_PREFIX } from "../explorer_v3/TokenBar";
import { COLUMNS, MEASURE_TABLES } from "../explorer_v3/catalog";
import type { MetricDraft } from "../explorer_v3/formula";

/**
 * V7: New measure and New segment are drafts typed in the bar, no modals.
 * A measure: its table, then its definition, then its name, and it's saved
 * to the library. A segment: its condition, then its name.
 */

/** The measure of a pill that is still being made. */
export const DRAFT_MEASURE_ID = "draft-measure";

/** A pill's segment that is still being made. */
export const DRAFT_SEGMENT_ID = "draft-segment";

export const INLINE_SEGMENT_PREFIX = "segment:inline-";

/** A bar option for a whole definition, like Sum([Total]). */
const EXPRESSION_PREFIX = "expr:";

/** V7: what the definition bar needs to make segments in place. */
export type InlineSegments = {
  conditionsForTerm: (
    measureId: string,
    query: string,
    exclude: string[],
  ) => BarItem[];
  tableOf: (measureId: string) => string;
  /** Saves a segment that is this condition; returns its id. */
  create: (measureId: string, condition: string, name: string) => string;
};

export type AggregationFunction = {
  short: string;
  label: string;
  numbersOnly: boolean;
  needsColumn: boolean;
  /** The name it gets by default, like the New measure modal gave it. */
  displayName: (column: string) => string;
};

export const FUNCTIONS: AggregationFunction[] = [
  {
    short: "count",
    label: "Count",
    numbersOnly: false,
    needsColumn: false,
    displayName: () => "Count",
  },
  {
    short: "sum",
    label: "Sum",
    numbersOnly: true,
    needsColumn: true,
    displayName: (column) => `Sum of ${column}`,
  },
  {
    short: "avg",
    label: "Average",
    numbersOnly: true,
    needsColumn: true,
    displayName: (column) => `Average of ${column}`,
  },
  {
    short: "distinct",
    label: "Distinct",
    numbersOnly: false,
    needsColumn: true,
    displayName: (column) => `Distinct values of ${column}`,
  },
  {
    short: "min",
    label: "Min",
    numbersOnly: true,
    needsColumn: true,
    displayName: (column) => `Min of ${column}`,
  },
  {
    short: "max",
    label: "Max",
    numbersOnly: true,
    needsColumn: true,
    displayName: (column) => `Max of ${column}`,
  },
];

export const TABLE_ITEMS: BarItem[] = [
  ...new Set(COLUMNS.map((column) => column.table)),
].map((table) => ({ id: table, label: table, icon: "table" }));

const functionItem = (fn: AggregationFunction): BarItem =>
  fn.needsColumn
    ? {
        id: `${DRAFT_PREFIX}${fn.label}(`,
        label: fn.label,
        icon: "sum",
        hint: `${fn.label}([…])`,
      }
    : {
        id: `${EXPRESSION_PREFIX}${fn.short}:`,
        label: fn.label,
        icon: "sum",
      };

/**
 * Prototype: a tiny parser for one aggregation on the table, like
 * `Sum([Total])`. First the functions, like a filter's columns, then the
 * columns the picked one takes.
 */
export function expressionItems(query: string, table: string): BarItem[] {
  const match = query
    .trim()
    .match(/^([a-z]*)\s*(\()?\s*\[?([^\])]*)\]?\s*\)?$/i);
  if (!match) {
    return [];
  }
  const word = match[1].toLowerCase();
  const fns = FUNCTIONS.filter((fn) =>
    match[2] != null
      ? fn.label.toLowerCase() === word
      : fn.label.toLowerCase().startsWith(word),
  );
  if (match[2] == null) {
    return fns.map(functionItem);
  }
  const text = match[3].trim().toLowerCase();
  const columns = fns.flatMap((fn) =>
    columnSpecsFor(fn, table)
      .filter((column) => column.column.toLowerCase().includes(text))
      .map(
        (column): BarItem => ({
          id: expressionIdOf(fn.short, column.column),
          label: column.column,
          icon: columnIcon(column.column, table),
        }),
      ),
  );
  // Back to the functions: clears what's typed.
  return [BACK_ITEM(DRAFT_PREFIX), ...columns];
}

const columnSpecsFor = (fn: AggregationFunction, table: string) =>
  COLUMNS.filter(
    (column) =>
      column.table === table &&
      column.via == null &&
      column.kind !== "date" &&
      (!fn.numbersOnly || column.kind === "number"),
  );

export const findFunction = (fnShort: string) =>
  FUNCTIONS.find((fn) => fn.short === fnShort);

/** The columns of a table that the function can aggregate. */
export const columnsFor = (fnShort: string, table: string): string[] => {
  const fn = findFunction(fnShort);
  return fn ? columnSpecsFor(fn, table).map((column) => column.column) : [];
};

/** Number or text icon of a table's column, as the suggestions show it. */
export const columnIcon = (
  columnName: string,
  table: string,
): "int" | "string" =>
  COLUMNS.some(
    (column) =>
      column.table === table &&
      column.column === columnName &&
      column.kind === "number",
  )
    ? "int"
    : "string";

/** The id of a definition, like `expr:sum:Total`, or `expr:count:`. */
export const expressionIdOf = (fnShort: string, column = "") =>
  `${EXPRESSION_PREFIX}${fnShort}:${column}`;

/** A grey Back at the top of a step's options. */
export const BACK_ITEM = (id: string): BarItem => ({
  id,
  label: "Back",
  icon: "chevronleft",
  isMuted: true,
});

export const isExpressionItem = (item: BarItem) =>
  item.id.startsWith(EXPRESSION_PREFIX);

const parseExpressionId = (id: string) => {
  const [short, column = ""] = id.slice(EXPRESSION_PREFIX.length).split(":");
  const fn = FUNCTIONS.find((candidate) => candidate.short === short);
  return fn ? { fn, column } : null;
};

/** The definition as an expression, like Sum([Total]). */
export const expressionOf = (id: string) => {
  const parsed = parseExpressionId(id);
  if (!parsed) {
    return "";
  }
  return parsed.fn.needsColumn
    ? `${parsed.fn.label}([${parsed.column}])`
    : parsed.fn.label;
};

/** The name a definition gets by default, like Sum of Total. */
export const defaultMeasureName = (id: string) => {
  const parsed = parseExpressionId(id);
  return parsed ? parsed.fn.displayName(parsed.column) : "";
};

/** Saves a measure to the library for real, so the chart can run it. */
export function useInlineMeasures() {
  const store = useStore();
  const { data: databases } = useListDatabasesQuery();
  const sample = databases?.data.find((database) => database.is_sample);
  const { data: tables = [] } = useListTablesQuery(
    sample ? { dbId: sample.id } : skipToken,
  );
  const [fetchTable] = useLazyGetTableQueryMetadataQuery();
  const [createMeasure] = useCreateMeasureMutation();
  const [updateMeasure] = useUpdateMeasureMutation();

  /** A query on the table with its metadata loaded, or null. */
  const queryFor = async (tableName: string): Promise<Lib.Query | null> => {
    const table = tables.find(
      (candidate) =>
        candidate.db_id === sample?.id && candidate.display_name === tableName,
    );
    if (!table || !sample) {
      return null;
    }
    await fetchTable({ id: table.id }, true);
    const provider = selectMetadataProvider(store.getState(), sample.id);
    const tableMetadata = Lib.tableOrCardMetadata(provider, table.id);
    return tableMetadata
      ? Lib.queryFromTableOrCardMetadata(provider, tableMetadata)
      : null;
  };

  /** The query of a definition on the table, or null if it can't be built. */
  const definitionOf = async (tableName: string, expressionId: string) => {
    const parsed = parseExpressionId(expressionId);
    const query = parsed ? await queryFor(tableName) : null;
    if (!parsed || !query) {
      return null;
    }
    const operator = Lib.availableAggregationOperators(query, -1).find(
      (candidate) =>
        Lib.displayInfo(query, -1, candidate).shortName === parsed.fn.short,
    );
    if (!operator) {
      return null;
    }
    const column = parsed.fn.needsColumn
      ? Lib.aggregationOperatorColumns(operator).find(
          (candidate) =>
            Lib.displayInfo(query, -1, candidate).displayName === parsed.column,
        )
      : undefined;
    return Lib.toJsQuery(
      Lib.aggregate(query, -1, Lib.aggregationClause(operator, column)),
    );
  };

  const save = async (
    tableName: string,
    definition: DatasetQuery | null,
    name: string,
  ): Promise<string | null> => {
    if (!definition) {
      return null;
    }
    const result = await createMeasure({ name, definition });
    if (result.error || !result.data) {
      return null;
    }
    MEASURE_TABLES[name] = tableName;
    return `measure:${result.data.id}`;
  };

  const create = async (
    tableName: string,
    expressionId: string,
    name: string,
  ) => save(tableName, await definitionOf(tableName, expressionId), name);

  /** Bar below: a measure that is a formula, like Sum([Total]) / Count(). */
  const createFromClause = (
    tableName: string,
    query: Lib.Query,
    clause: Lib.ExpressionClause,
    name: string,
  ) => save(tableName, Lib.toJsQuery(Lib.aggregate(query, -1, clause)), name);

  /** Bar below: a measure made here gets another function or name. */
  const update = async (
    measureId: string,
    tableName: string,
    expressionId: string,
    name: string,
  ): Promise<boolean> => {
    const definition = await definitionOf(tableName, expressionId);
    if (!definition) {
      return false;
    }
    const result = await updateMeasure({
      id: Number(measureId.slice("measure:".length)),
      name,
      definition,
      revision_message: "Edited in the metric definition",
    });
    if (result.error) {
      return false;
    }
    MEASURE_TABLES[name] = tableName;
    return true;
  };

  /** V7 and later: a measure renamed from its pill in the bar. */
  const rename = async (
    measureId: string,
    oldName: string,
    name: string,
  ): Promise<boolean> => {
    const result = await updateMeasure({
      id: Number(measureId.slice("measure:".length)),
      name,
      revision_message: "Renamed in the metric definition",
    });
    if (result.error) {
      return false;
    }
    // The faked catalogue finds a measure's table by its name.
    if (oldName in MEASURE_TABLES) {
      MEASURE_TABLES[name] = MEASURE_TABLES[oldName];
    }
    return true;
  };

  return {
    create,
    update,
    rename,
    queryFor,
    createFromClause,
    databaseId: sample?.id,
    isReady: sample != null && tables.length > 0,
  };
}

/** The draft without what is still being made, so it can run. */
export function withoutDrafts(draft: MetricDraft): MetricDraft {
  const index = draft.formula.findIndex(
    (token) => token.kind === "term" && token.measureId === DRAFT_MEASURE_ID,
  );
  // A draft pill goes with the operator that joins it to the rest.
  const joiner = index > 0 ? index - 1 : index + 1;
  const formula =
    index < 0
      ? draft.formula
      : draft.formula.filter(
          (token, i) => i !== index && !(i === joiner && token.kind === "op"),
        );
  return {
    ...draft,
    formula: formula.map((token) =>
      token.kind === "term"
        ? {
            ...token,
            filters: token.filters.filter((id) => id !== DRAFT_SEGMENT_ID),
          }
        : token,
    ),
  };
}
