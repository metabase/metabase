import { match } from "ts-pattern";

import type {
  ExternalEditorProps,
  FilterBarAdapter,
  FilterParts,
  PillContent,
  ValueKind,
} from "metabase/filter-bar";
import {
  getDateFilterValueLabel,
  isDatePickerValue,
} from "metabase/querying/filters/utils/dates";
import { isNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import type { DateFormattingSettings } from "metabase-types/api";

import {
  ExpressionWidget,
  ExpressionWidgetHeader,
} from "../../../components/expressions";
import { FilterPickerBody } from "../FilterPicker/FilterPickerBody";

import {
  CustomExpression,
  type CustomExpressionHost,
} from "./CustomExpression";
import { buildBooleanFilterClause, readBooleanParts } from "./booleans";
import {
  CUSTOM_EXPRESSION_EDITOR_KEY,
  FILTER_PICKER_EDITOR_KEY,
  getColumnGroups,
  toFilterColumn,
} from "./columns";
import { buildDateFilterClause, readDateParts } from "./dates";
import {
  buildFilterClause,
  findOperator,
  getOperators,
  isCaseSensitive,
  readValue,
} from "./operators";
import { toFilterClause } from "./query-to-trees";
import { StatsContextProvider } from "./stats/StatsContext";
import { renderValuePicker } from "./value-pickers/value-pickers";

const toFilter = (
  query: Lib.Query,
  stageIndex: number,
  { column: { value: column }, operator, values }: FilterParts,
) => {
  if (!Lib.isColumnMetadata(column)) {
    return null;
  }
  const clause = match(column)
    .when(Lib.isDateOrDateTime, () =>
      buildDateFilterClause(column, operator.operator, values),
    )
    .when(Lib.isBoolean, () =>
      buildBooleanFilterClause(column, operator.operator),
    )
    .otherwise(() =>
      buildFilterClause(column, operator.operator, values.map(String)),
    );
  return clause ? toFilterClause(query, stageIndex, clause) : null;
};

const formatValues = (
  { values }: FilterParts,
  dateFormatting: DateFormattingSettings | undefined,
) => {
  const [value] = values;
  return isDatePickerValue(value)
    ? getDateFilterValueLabel(value, { formattingSettings: dateFormatting })
    : values.map(String).join(", ");
};

const hasValueCount = (valueKind: ValueKind, valueCount: number) =>
  match(valueKind)
    .with("none", () => valueCount === 0)
    .with("single", "picker", () => valueCount === 1)
    .with("range", () => valueCount === 2)
    .with("multi", () => valueCount > 0)
    .exhaustive();

const toPillColumn = (
  query: Lib.Query,
  stageIndex: number,
  columnArg: Lib.ColumnMetadata,
) => {
  const columns = Lib.filterableColumns(query, stageIndex);
  const column =
    Lib.findMatchingColumn(query, stageIndex, columnArg, columns) ?? columnArg;
  const { longDisplayName } = Lib.displayInfo(query, stageIndex, column);
  return {
    column,
    filterColumn: toFilterColumn(query, stageIndex, column, longDisplayName),
  };
};

// Lib's typed filter builders write multi-value `=` and `!=` as `in` and `not-in`
const OPERATOR_ALIASES = new Map<
  Lib.ExpressionOperator,
  Lib.ExpressionOperator
>([
  ["in", "="],
  ["not-in", "!="],
]);

const toParts = (
  query: Lib.Query,
  stageIndex: number,
  filter: Lib.FilterClause,
): FilterParts | null => {
  const typedParts =
    readDateParts(query, stageIndex, filter) ??
    readBooleanParts(query, stageIndex, filter);
  if (typedParts) {
    const { column, operator, values } = typedParts;
    const { filterColumn } = toPillColumn(query, stageIndex, column);
    return { column: filterColumn, operator, values };
  }
  const expression = Lib.expressionParts(query, stageIndex, filter);
  if (!Lib.isExpressionParts(expression)) {
    return null;
  }
  const { operator, args, options } = expression;
  const [columnArg, ...valueArgs] = args;
  if (!Lib.isColumnMetadata(columnArg) || isCaseSensitive(operator, options)) {
    return null;
  }
  const { column, filterColumn } = toPillColumn(query, stageIndex, columnArg);
  const columnOperator = findOperator(
    column,
    OPERATOR_ALIASES.get(operator) ?? operator,
  );
  const values = valueArgs.map(readValue).filter(isNotNull);
  const isSimple =
    columnOperator &&
    values.length === valueArgs.length &&
    hasValueCount(columnOperator.valueKind, values.length);
  if (!isSimple) {
    return null;
  }
  return {
    column: filterColumn,
    operator: columnOperator,
    values,
  };
};

const toPill = (
  query: Lib.Query,
  stageIndex: number,
  filter: Lib.FilterClause,
): PillContent => {
  const { longDisplayName: displayName } = Lib.displayInfo(
    query,
    stageIndex,
    filter,
  );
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

type QueryAdapterCallbacks = {
  onCustomExpressionCreate?: () => void;
};

type QueryExternalEditorProps = ExternalEditorProps<Lib.FilterClause> &
  QueryAdapterCallbacks;

const renderExternalEditor = (
  query: Lib.Query,
  stageIndex: number,
  {
    editor,
    filter,
    column: filterColumn,
    onChange,
    onClose,
    onCustomExpressionCreate,
  }: QueryExternalEditorProps,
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
        onChangeClause={(_name, clause) => {
          handleChange(clause);
          if (!filter) {
            onCustomExpressionCreate?.();
          }
        }}
        onClose={onClose}
      />
    ))
    .with(FILTER_PICKER_EDITOR_KEY, () => {
      const column = filter
        ? Lib.filterParts(query, stageIndex, filter)?.column
        : filterColumn?.value;
      return Lib.isColumnMetadata(column) ? (
        <FilterPickerBody
          query={query}
          stageIndex={stageIndex}
          column={column}
          filter={filter}
          onChange={handleChange}
          onBack={filter ? undefined : onClose}
        />
      ) : null;
    })
    .otherwise(() => null);
};

type QueryAdapterOptions = QueryAdapterCallbacks & {
  customExpressionHost?: CustomExpressionHost;
};

export const createQueryAdapter = (
  query: Lib.Query,
  stageIndexes: number[],
  dateFormatting?: DateFormattingSettings,
  { onCustomExpressionCreate, customExpressionHost }: QueryAdapterOptions = {},
): FilterBarAdapter<Lib.FilterClause> => ({
  PopoverContext: StatsContextProvider,
  inlineEditor: customExpressionHost && {
    editor: CUSTOM_EXPRESSION_EDITOR_KEY,
    beforeOpen: customExpressionHost.beforeOpen,
  },
  tree: (treeIndex) => {
    const stageIndex = stageIndexes[treeIndex];
    return {
      columnGroups: () => getColumnGroups(query, stageIndexes, stageIndex),
      operators: ({ value: column }) =>
        Lib.isColumnMetadata(column) ? getOperators(column) : [],
      toFilter: (parts) => toFilter(query, stageIndex, parts),
      toPill: (filter) => toPill(query, stageIndex, filter),
      formatValues: (parts) => formatValues(parts, dateFormatting),
      renderExternalEditor: (props) =>
        customExpressionHost &&
        props.editor === CUSTOM_EXPRESSION_EDITOR_KEY ? (
          <CustomExpression
            {...props}
            query={query}
            stageIndex={stageIndex}
            renderEditor={customExpressionHost.renderEditor}
            onCreate={onCustomExpressionCreate}
          />
        ) : (
          renderExternalEditor(query, stageIndex, {
            ...props,
            onCustomExpressionCreate,
          })
        ),
      renderValuePicker: (props) => renderValuePicker(query, stageIndex, props),
    };
  },
});
