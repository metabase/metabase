import { match } from "ts-pattern";

import type {
  ExternalEditorProps,
  FilterBarAdapter,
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

import {
  CUSTOM_EXPRESSION_EDITOR_KEY,
  FILTER_PICKER_EDITOR_KEY,
  getColumnGroups,
  toFilterColumn,
} from "./columns";
import { readDateOperator } from "./dates";
import { buildFilterClause, findOperator, getOperators } from "./operators";
import { toFilterClause } from "./query-to-trees";
import { renderValuePicker } from "./value-pickers/value-pickers";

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
    .with("single", "picker", () => valueCount === 1)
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
  const { longDisplayName } = Lib.displayInfo(query, stageIndex, column);
  if (Lib.isDateOrDateTime(column)) {
    const operator = readDateOperator(query, stageIndex, filter);
    return operator
      ? {
          column: toFilterColumn(column, longDisplayName),
          operator,
          values: [],
        }
      : null;
  }
  const columnOperator = findOperator(column, operator);
  const values = valueArgs.filter((arg) => typeof arg !== "object");
  const isSimple =
    columnOperator &&
    values.length === valueArgs.length &&
    hasValueCount(columnOperator.valueKind, values.length);
  if (!isSimple) {
    return null;
  }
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
  return Lib.isStandardFilter(query, stageIndex, filter)
    ? {
        type: "opaque",
        displayName,
        icon: "filter",
        editor: FILTER_PICKER_EDITOR_KEY,
      }
    : {
        type: "opaque",
        displayName,
        icon: "function",
        editor: CUSTOM_EXPRESSION_EDITOR_KEY,
      };
};

const renderExternalEditor = (
  query: Lib.Query,
  stageIndex: number,
  { editor, filter, onChange, onClose }: ExternalEditorProps<Lib.FilterClause>,
) => {
  const handleChange = (filter: Lib.Filterable) =>
    onChange(toFilterClause(query, stageIndex, filter));
  return match(editor)
    .with(CUSTOM_EXPRESSION_EDITOR_KEY, () => (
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
    ))
    .with(FILTER_PICKER_EDITOR_KEY, () => {
      const column =
        filter && Lib.filterParts(query, stageIndex, filter)?.column;
      return column ? (
        <FilterPickerBody
          query={query}
          stageIndex={stageIndex}
          column={column}
          filter={filter}
          onChange={handleChange}
        />
      ) : null;
    })
    .otherwise(() => null);
};

export const createQueryAdapter = (
  sourceQuery: Lib.Query,
): FilterBarAdapter<Lib.FilterClause> => {
  const query = Lib.ensureFilterStage(sourceQuery);
  return {
    tree: (stageIndex) => ({
      columnGroups: () => getColumnGroups(query, stageIndex),
      operators: ({ value: column }) =>
        Lib.isColumnMetadata(column) ? getOperators(column) : [],
      toFilter: (parts) => toFilter(query, stageIndex, parts),
      toPill: (filter) => toPill(query, stageIndex, filter),
      formatValues: ({ values }) => values.map(String).join(", "),
      renderExternalEditor: (props) =>
        renderExternalEditor(query, stageIndex, props),
      renderValuePicker: (props) => renderValuePicker(query, stageIndex, props),
    }),
  };
};
