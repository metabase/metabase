import { match } from "ts-pattern";

import type {
  ExternalEditorProps,
  FilterBarAdapter,
  FilterParts,
  PillContent,
  ValueKind,
} from "metabase/filter-bar";
import * as Lib from "metabase-lib";

import { FilterPicker } from "../FilterPicker";
import { FilterPickerBody } from "../FilterPicker/FilterPickerBody";

import { getColumnGroups, toFilterColumn } from "./columns";
import { buildFilterClause, findOperator, getOperators } from "./operators";
import { toFilterClause } from "./query-to-stages";

const toFilter = (
  query: Lib.Query,
  stageIndex: number,
  { column: { value: column }, operator, values }: FilterParts,
) => {
  const clause =
    Lib.isColumnMetadata(column) &&
    buildFilterClause(column, operator.operator, values.map(String));
  return clause ? toFilterClause(query, stageIndex, clause) : null;
};

const hasValueCount = (valueKind: ValueKind, valueCount: number) =>
  match(valueKind)
    .with("none", () => valueCount === 0)
    .with("single", () => valueCount === 1)
    .with("range", () => valueCount === 2)
    .with("multi", () => valueCount > 0)
    .exhaustive();

const toParts = (
  query: Lib.Query,
  stageIndex: number,
  filter: Lib.FilterClause,
): FilterParts | null => {
  const { operator, args, options } = Lib.expressionParts(
    query,
    stageIndex,
    filter,
  );
  const [columnArg, ...valueArgs] = args;
  if (!Lib.isColumnMetadata(columnArg) || options["case-sensitive"]) {
    return null;
  }
  const columns = Lib.filterableColumns(query, stageIndex);
  const column =
    Lib.findMatchingColumn(query, stageIndex, columnArg, columns) ?? columnArg;
  const columnOperator = findOperator(column, operator);
  const values = valueArgs.filter((arg) => typeof arg !== "object");
  const isSimple =
    columnOperator &&
    values.length === valueArgs.length &&
    hasValueCount(columnOperator.valueKind, values.length);
  if (!isSimple) {
    return null;
  }
  const { longDisplayName } = Lib.displayInfo(query, stageIndex, column);
  return {
    column: toFilterColumn(column, longDisplayName),
    operator: columnOperator,
    values: values.map(String),
  };
};

const toPill = (
  query: Lib.Query,
  stageIndex: number,
  filter: Lib.FilterClause,
): PillContent => {
  const { displayName } = Lib.displayInfo(query, stageIndex, filter);
  if (Lib.isSegmentFilter(query, stageIndex, filter)) {
    return { type: "opaque", displayName, icon: "segment" };
  }
  const parts = toParts(query, stageIndex, filter);
  return parts
    ? { type: "parts", parts }
    : { type: "opaque", displayName, icon: "filter" };
};

const renderExternalEditor = (
  query: Lib.Query,
  stageIndex: number,
  { onChange, onClose, ...props }: ExternalEditorProps<Lib.FilterClause>,
) => {
  const handleChange = (filter: Lib.Filterable) =>
    onChange(toFilterClause(query, stageIndex, filter));
  if (props.type === "new" && props.column) {
    const { value: column } = props.column;
    return Lib.isColumnMetadata(column) ? (
      <FilterPickerBody
        query={query}
        stageIndex={stageIndex}
        column={column}
        onChange={handleChange}
      />
    ) : null;
  }
  return (
    <FilterPicker
      query={query}
      stageIndex={stageIndex}
      filter={props.type === "edit" ? props.filter : undefined}
      onSelect={handleChange}
      onClose={onClose}
    />
  );
};

export const createQueryAdapter = (
  sourceQuery: Lib.Query,
): FilterBarAdapter<Lib.FilterClause> => {
  const query = Lib.ensureFilterStage(sourceQuery);
  return {
    stage: (stageIndex) => ({
      columnGroups: () => getColumnGroups(query, stageIndex),
      operators: ({ value: column }) =>
        Lib.isColumnMetadata(column) ? getOperators(column) : null,
      toFilter: (parts) => toFilter(query, stageIndex, parts),
      toPill: (filter) => toPill(query, stageIndex, filter),
      formatValues: ({ values }) => values.map(String).join(", "),
      renderExternalEditor: (props) =>
        renderExternalEditor(query, stageIndex, props),
    }),
  };
};
