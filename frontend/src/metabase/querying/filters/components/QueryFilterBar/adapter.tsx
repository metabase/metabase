import { match } from "ts-pattern";

import type {
  FilterBarAdapter,
  FilterEditorProps,
  FilterParts,
  PillContent,
  ValueKind,
} from "metabase/filter-bar";
import * as Lib from "metabase-lib";

import {
  ExpressionWidget,
  ExpressionWidgetHeader,
} from "../../../components/expressions";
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
  if (parts) {
    return { type: "parts", parts };
  }
  const icon = Lib.isStandardFilter(query, stageIndex, filter)
    ? "filter"
    : "function";
  return { type: "opaque", displayName, icon };
};

const getEditedColumn = (
  query: Lib.Query,
  stageIndex: number,
  props: FilterEditorProps<Lib.FilterClause>,
) => {
  if (props.type === "new") {
    const value = props.column?.value;
    return Lib.isColumnMetadata(value) ? value : null;
  }
  return Lib.isStandardFilter(query, stageIndex, props.filter)
    ? Lib.filterParts(query, stageIndex, props.filter)?.column
    : null;
};

const renderFilterEditor = (
  query: Lib.Query,
  stageIndex: number,
  props: FilterEditorProps<Lib.FilterClause>,
) => {
  const { onChange, onClose } = props;
  const filter = props.type === "edit" ? props.filter : undefined;
  const handleChange = (filter: Lib.Filterable) =>
    onChange(toFilterClause(query, stageIndex, filter));
  if (filter && Lib.isSegmentFilter(query, stageIndex, filter)) {
    return null;
  }
  const column = getEditedColumn(query, stageIndex, props);
  if (column) {
    return (
      <FilterPickerBody
        query={query}
        stageIndex={stageIndex}
        column={column}
        filter={filter}
        onChange={handleChange}
      />
    );
  }
  return (
    <ExpressionWidget
      query={query}
      stageIndex={stageIndex}
      availableColumns={Lib.expressionableColumns(query, stageIndex)}
      clause={filter}
      expressionMode="filter"
      header={<ExpressionWidgetHeader onBack={onClose} />}
      onChangeClause={(_name, clause) => handleChange(clause)}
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
      renderFilterEditor: (props) =>
        renderFilterEditor(query, stageIndex, props),
    }),
  };
};
