import { match } from "ts-pattern";

import { getColumnGroupIcon } from "metabase/common/utils/column-groups";
import { getColumnIcon } from "metabase/common/utils/columns";
import type {
  ColumnGroup,
  FilterBarAdapter,
  FilterColumn,
  FilterEditorProps,
  FilterParts,
  PillContent,
  ValueKind,
} from "metabase/filter-bar";
import * as Lib from "metabase-lib";

import { FilterPicker } from "../FilterPicker";
import { getFilterColumnGroups } from "../FilterPicker/FilterColumnPicker";
import { FilterPickerBody } from "../FilterPicker/FilterPickerBody";

import { buildFilterClause, findOperator, getOperators } from "./operators";
import { toFilterClause } from "./query-to-stages";

const toFilterColumn = (
  column: Lib.ColumnMetadata,
  label: string,
): FilterColumn => ({
  value: column,
  label,
  icon: getColumnIcon(column),
});

const getColumn = ({ value }: FilterColumn) =>
  Lib.isColumnMetadata(value) ? value : null;

const toFilter = (
  query: Lib.Query,
  stageIndex: number,
  { column: filterColumn, operator, values }: FilterParts,
) => {
  const column = getColumn(filterColumn);
  const clause =
    column && buildFilterClause(column, operator.operator, values.map(String));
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

const renderFilterEditor = (
  query: Lib.Query,
  stageIndex: number,
  { onChange, onClose, ...props }: FilterEditorProps<Lib.FilterClause>,
) => {
  const handleChange = (filter: Lib.Filterable) =>
    onChange(toFilterClause(query, stageIndex, filter));
  if (props.type === "new" && props.column) {
    const column = getColumn(props.column);
    return column ? (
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

const getColumnGroups = (
  query: Lib.Query,
  stageIndex: number,
): ColumnGroup<Lib.FilterClause>[] =>
  getFilterColumnGroups(
    query,
    Lib.stageIndexes(query).filter((index) => index >= stageIndex),
  ).map(
    ({
      name,
      groupInfo,
      stageIndex,
      segmentItems,
      columnItems,
    }): ColumnGroup<Lib.FilterClause> => ({
      label: name,
      icon: getColumnGroupIcon(groupInfo),
      sections: [
        {
          items: segmentItems.map(({ segment, displayName }) => ({
            type: "filter",
            filter: toFilterClause(query, stageIndex, segment),
            label: displayName,
            icon: "segment",
          })),
        },
        {
          items: columnItems.map(({ column, displayName }) => ({
            type: "column",
            column: toFilterColumn(column, displayName),
            targetStage: stageIndex,
          })),
        },
      ],
    }),
  );

export const createQueryAdapter = (
  sourceQuery: Lib.Query,
): FilterBarAdapter<Lib.FilterClause> => {
  const query = Lib.ensureFilterStage(sourceQuery);
  return {
    stage: (stageIndex) => ({
      columnGroups: () => getColumnGroups(query, stageIndex),
      operators: (filterColumn) => {
        const column = getColumn(filterColumn);
        return column ? getOperators(column) : null;
      },
      toFilter: (parts) => toFilter(query, stageIndex, parts),
      toPill: (filter) => toPill(query, stageIndex, filter),
      formatValues: ({ values }) => values.map(String).join(", "),
      renderFilterEditor: (props) =>
        renderFilterEditor(query, stageIndex, props),
    }),
  };
};
