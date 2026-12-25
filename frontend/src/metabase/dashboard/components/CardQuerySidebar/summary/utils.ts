/*
 * PROTOTYPE: a copy of the summarize sidebar's logic from the prototype on the
 * "prototype-dashboard-summarize" branch (query_builder/components/view/
 * SummarySidebar). The card builder is built on this version, which differs
 * from the summarize sidebar on master.
 */
import { t } from "ttag";
import _ from "underscore";

import { diagnoseAndCompile } from "metabase/querying/expressions";
import * as Lib from "metabase-lib";
import type {
  Database,
  PivotTableColumnSplitSetting,
} from "metabase-types/api";

import type {
  SummaryBase,
  SummaryDefinition,
  SummaryDimension,
  SummaryDimensionWellId,
  SummaryDragItem,
  SummaryExpression,
  SummaryExpressionMode,
  SummaryValue,
  SummaryWellId,
} from "./types";

const DEFAULT_FORMULA_NAME_MAX_LENGTH = 40;

export function getSummaryBase(dataQuery: Lib.Query): SummaryBase {
  const stageIndex = -1;
  const isAggregated =
    Lib.aggregations(dataQuery, stageIndex).length > 0 ||
    Lib.breakouts(dataQuery, stageIndex).length > 0;
  if (isAggregated) {
    return { query: Lib.appendStage(dataQuery), stageIndex };
  }

  // sorting, limits, and hidden columns only make sense for raw rows; keep filters and joins
  const withoutOrderBys = Lib.removeOrderBys(dataQuery, stageIndex);
  const withoutLimit = Lib.limit(withoutOrderBys, stageIndex, null);
  return {
    query: Lib.withFields(withoutLimit, stageIndex, []),
    stageIndex,
  };
}

type SavedAggregationRef = { type: "metric" | "measure"; id: number };

/** The metric or measure that an aggregation of the query refers to, read from its MBQL. */
export function getAggregationRef(
  query: Lib.Query,
  stageIndex: number,
  aggregationIndex: number,
): SavedAggregationRef | null {
  const jsQuery: unknown = Lib.toJsQuery(query);
  const stages =
    typeof jsQuery === "object" && jsQuery != null && "stages" in jsQuery
      ? jsQuery.stages
      : null;
  const stage: unknown = Array.isArray(stages) ? stages.at(stageIndex) : null;
  const aggregations =
    typeof stage === "object" && stage != null && "aggregation" in stage
      ? stage.aggregation
      : null;
  const clause: unknown = Array.isArray(aggregations)
    ? aggregations[aggregationIndex]
    : null;
  if (!Array.isArray(clause)) {
    return null;
  }
  const type: unknown = clause[0];
  const id: unknown = clause[2];
  return (type === "metric" || type === "measure") && typeof id === "number"
    ? { type, id }
    : null;
}

const savedAggregationIds = new WeakMap<object, number | null>();

/**
 * The id of a metric or a measure. Their display info has no id, and two of them can have the
 * same name, so the id is read from the clause they make.
 */
export function getSavedAggregationId(
  { query, stageIndex }: SummaryBase,
  item: Lib.MetricMetadata | Lib.MeasureMetadata,
): number | null {
  const cached = savedAggregationIds.get(item);
  if (cached !== undefined) {
    return cached;
  }
  const aggregated = Lib.aggregate(query, stageIndex, item);
  const index = Lib.aggregations(aggregated, stageIndex).length - 1;
  const id = getAggregationRef(aggregated, stageIndex, index)?.id ?? null;
  savedAggregationIds.set(item, id);
  return id;
}

export function getItemKey(
  base: SummaryBase,
  item: Lib.ColumnMetadata | Lib.MetricMetadata | Lib.MeasureMetadata,
): string {
  // `legacyRef` on master takes only a column: a metric or a measure throws there
  if (Lib.isMetricMetadata(item)) {
    return JSON.stringify(["metric", getSavedAggregationId(base, item)]);
  }
  if (Lib.isMeasureMetadata(item)) {
    return JSON.stringify(["measure", getSavedAggregationId(base, item)]);
  }
  return JSON.stringify(Lib.legacyRef(base.query, base.stageIndex, item));
}

export function getColumnLabel(
  { query, stageIndex }: SummaryBase,
  column: Lib.ColumnMetadata,
): string {
  return Lib.displayInfo(query, stageIndex, column).displayName;
}

export function getMetricLabel(
  { query, stageIndex }: SummaryBase,
  metric: Lib.MetricMetadata,
): string {
  return Lib.displayInfo(query, stageIndex, metric).displayName;
}

type SummaryColumnSection = {
  name: string;
  columns: Lib.ColumnMetadata[];
};

export function getColumnSections(
  base: SummaryBase,
  searchText: string,
): SummaryColumnSection[] {
  const { query, stageIndex } = base;
  const normalizedSearchText = searchText.trim().toLowerCase();
  const columns = Lib.breakoutableColumns(query, stageIndex).filter(
    (column) =>
      normalizedSearchText.length === 0 ||
      getColumnLabel(base, column).toLowerCase().includes(normalizedSearchText),
  );

  return Lib.groupColumns(columns).map((group) => ({
    name: Lib.displayInfo(query, stageIndex, group).displayName,
    columns: Lib.getColumnsFromColumnGroup(group),
  }));
}

export function getMeasureLabel(
  { query, stageIndex }: SummaryBase,
  measure: Lib.MeasureMetadata,
): string {
  return Lib.displayInfo(query, stageIndex, measure).displayName;
}

export function getAvailableMeasures(base: SummaryBase): Lib.MeasureMetadata[] {
  return Lib.availableMeasures(base.query, base.stageIndex);
}

export function getAvailableMetrics(
  base: SummaryBase,
  searchText: string,
): Lib.MetricMetadata[] {
  const normalizedSearchText = searchText.trim().toLowerCase();
  return Lib.availableMetrics(base.query, base.stageIndex).filter(
    (metric) =>
      normalizedSearchText.length === 0 ||
      getMetricLabel(base, metric).toLowerCase().includes(normalizedSearchText),
  );
}

function findOperator(
  { query, stageIndex }: SummaryBase,
  shortName: string,
): Lib.AggregationOperator | undefined {
  return Lib.availableAggregationOperators(query, stageIndex).find(
    (operator) =>
      Lib.displayInfo(query, stageIndex, operator).shortName === shortName,
  );
}

function findOperatorColumn(
  base: SummaryBase,
  operator: Lib.AggregationOperator,
  column: Lib.ColumnMetadata,
): Lib.ColumnMetadata | null {
  return Lib.findMatchingColumn(
    base.query,
    base.stageIndex,
    column,
    Lib.aggregationOperatorColumns(operator),
  );
}

type SummaryOperatorOption = {
  shortName: string;
  displayName: string;
};

/** Aggregation operators that can be applied to `column`, e.g. "Sum of ..." for numbers. */
export function getColumnOperatorOptions(
  base: SummaryBase,
  column: Lib.ColumnMetadata,
): SummaryOperatorOption[] {
  const { query, stageIndex } = base;
  return Lib.availableAggregationOperators(query, stageIndex)
    .map((operator) => ({
      operator,
      info: Lib.displayInfo(query, stageIndex, operator),
    }))
    .filter(
      ({ operator, info }) =>
        info.requiresColumn &&
        findOperatorColumn(base, operator, column) != null,
    )
    .map(({ info }) => ({
      shortName: info.shortName,
      displayName: info.displayName,
    }));
}

function getDefaultOperatorShortName(
  base: SummaryBase,
  column: Lib.ColumnMetadata,
): string | null {
  const shortNames = getColumnOperatorOptions(base, column).map(
    (option) => option.shortName,
  );
  return (
    ["sum", "distinct"].find((shortName) => shortNames.includes(shortName)) ??
    shortNames[0] ??
    null
  );
}

type SummaryOperatorValue = Extract<SummaryValue, { type: "count" | "column" }>;

/** The aggregation a count or column value stands for, e.g. `Sum([Total])`. */
function getOperatorClause(
  base: SummaryBase,
  value: SummaryOperatorValue,
): Lib.AggregationClause | null {
  if (value.type === "count") {
    const operator = findOperator(base, "count");
    return operator ? Lib.aggregationClause(operator) : null;
  }
  const operator = findOperator(base, value.operatorShortName);
  const column = operator
    ? findOperatorColumn(base, operator, value.column)
    : null;
  return operator && column ? Lib.aggregationClause(operator, column) : null;
}

function getAggregable(
  base: SummaryBase,
  value: SummaryValue,
): Lib.Aggregable | null {
  switch (value.type) {
    case "count":
    case "column":
      return getOperatorClause(base, value);
    case "metric": {
      const metricKey = getItemKey(base, value.metric);
      return (
        Lib.availableMetrics(base.query, base.stageIndex).find(
          (metric) => getItemKey(base, metric) === metricKey,
        ) ?? null
      );
    }
    case "measure": {
      const measureKey = getItemKey(base, value.measure);
      return (
        getAvailableMeasures(base).find(
          (measure) => getItemKey(base, measure) === measureKey,
        ) ?? null
      );
    }
    case "expression":
      return Lib.withExpressionName(
        value.expression.clause,
        value.expression.name,
      );
  }
}

function getUniqueName(name: string, usedNames: Set<string>): string {
  let uniqueName = name;
  for (let index = 2; usedNames.has(uniqueName.toLowerCase()); index++) {
    uniqueName = `${name} (${index})`;
  }
  usedNames.add(uniqueName.toLowerCase());
  return uniqueName;
}

/**
 * The names custom-column dimensions are added to the stage under, keyed by item id: their own
 * names, made unique against each other and the stage's existing custom columns.
 */
function getDimensionExpressionNames(
  { query, stageIndex }: SummaryBase,
  dimensions: SummaryDimension[],
): Map<string, string> {
  const usedNames = new Set(
    Lib.expressions(query, stageIndex).map((expression) =>
      Lib.displayInfo(query, stageIndex, expression).displayName.toLowerCase(),
    ),
  );
  const names = new Map<string, string>();
  dimensions.forEach((dimension) => {
    if ("expression" in dimension) {
      names.set(
        dimension.id,
        getUniqueName(dimension.expression.name, usedNames),
      );
    }
  });
  return names;
}

function findExpressionColumn(
  query: Lib.Query,
  stageIndex: number,
  columns: Lib.ColumnMetadata[],
  expressionName: string,
): Lib.ColumnMetadata | null {
  return (
    columns.find((column) => {
      const info = Lib.displayInfo(query, stageIndex, column);
      return info.isCalculated && info.displayName === expressionName;
    }) ?? null
  );
}

/**
 * Builds the summary query: rows then columns as breakouts, values as aggregations, in well order.
 * Custom-column dimensions are added to the stage as expressions first, so they can be grouped by.
 * Returns `null` when an item no longer resolves against the base query (e.g. a removed join).
 */
export function buildSummaryQuery(
  base: SummaryBase,
  definition: SummaryDefinition,
): Lib.Query | null {
  const { stageIndex } = base;
  const dimensions = [...definition.rows, ...definition.columns];
  const expressionNames = getDimensionExpressionNames(base, dimensions);
  let query = base.query;

  for (const dimension of dimensions) {
    const expressionName = expressionNames.get(dimension.id);
    if ("expression" in dimension && expressionName != null) {
      query = Lib.expression(
        query,
        stageIndex,
        expressionName,
        dimension.expression.clause,
      );
    }
  }

  const breakoutableColumns = Lib.breakoutableColumns(query, stageIndex);
  for (const dimension of dimensions) {
    const expressionName = expressionNames.get(dimension.id);
    const column =
      "expression" in dimension
        ? findExpressionColumn(
            query,
            stageIndex,
            breakoutableColumns,
            expressionName ?? dimension.expression.name,
          )
        : Lib.findMatchingColumn(
            query,
            stageIndex,
            dimension.column,
            breakoutableColumns,
          );
    if (column == null) {
      return null;
    }
    query = Lib.breakout(
      query,
      stageIndex,
      Lib.withDefaultBucket(query, stageIndex, column),
    );
  }

  for (const value of definition.values) {
    const aggregable = getAggregable(base, value);
    if (aggregable == null) {
      return null;
    }
    query = Lib.aggregate(query, stageIndex, aggregable);
  }

  return query;
}

function getFallbackValueLabel(base: SummaryBase, value: SummaryValue) {
  switch (value.type) {
    case "count":
      return t`Count of rows`;
    case "column":
      return getColumnLabel(base, value.column);
    case "metric":
      return getMetricLabel(base, value.metric);
    case "measure":
      return getMeasureLabel(base, value.measure);
    case "expression":
      return value.expression.name;
  }
}

function getFallbackDimensionLabel(
  base: SummaryBase,
  dimension: SummaryDimension,
) {
  return "expression" in dimension
    ? dimension.expression.name
    : getColumnLabel(base, dimension.column);
}

/**
 * Chip labels keyed by item id. Labels come from the built summary query when it resolves, so
 * they include default buckets ("Created At: Month") and aggregation names ("Sum of Total").
 */
export function getItemLabels(
  base: SummaryBase,
  definition: SummaryDefinition,
  summaryQuery: Lib.Query | null,
): Map<string, string> {
  const { stageIndex } = base;
  const breakoutLabels = summaryQuery
    ? Lib.breakouts(summaryQuery, stageIndex).map(
        (breakout) =>
          Lib.displayInfo(summaryQuery, stageIndex, breakout).displayName,
      )
    : [];
  const aggregationLabels = summaryQuery
    ? Lib.aggregations(summaryQuery, stageIndex).map(
        (aggregation) =>
          Lib.displayInfo(summaryQuery, stageIndex, aggregation).displayName,
      )
    : [];

  const labels = new Map<string, string>();
  [...definition.rows, ...definition.columns].forEach((dimension, index) => {
    labels.set(
      dimension.id,
      breakoutLabels[index] ?? getFallbackDimensionLabel(base, dimension),
    );
  });
  definition.values.forEach((value, index) => {
    labels.set(
      value.id,
      aggregationLabels[index] ?? getFallbackValueLabel(base, value),
    );
  });
  return labels;
}

/** The summary's result column names, as the results table keys its cells: breakouts, rows first, then aggregations. */
function getResultColumnNames(summaryQuery: Lib.Query, stageIndex: number) {
  const columnInfos = Lib.returnedColumns(summaryQuery, stageIndex).map(
    (column) => Lib.displayInfo(summaryQuery, stageIndex, column),
  );
  return {
    breakoutNames: columnInfos
      .filter((info) => info.isBreakout)
      .map((info) => info.name),
    aggregationNames: columnInfos
      .filter((info) => info.isAggregation)
      .map((info) => info.name),
  };
}

export function getPivotColumnSplit(
  summaryQuery: Lib.Query,
  stageIndex: number,
  definition: SummaryDefinition,
): PivotTableColumnSplitSetting {
  const { breakoutNames, aggregationNames } = getResultColumnNames(
    summaryQuery,
    stageIndex,
  );
  const rowCount = definition.rows.length;
  return {
    rows: breakoutNames.slice(0, rowCount),
    columns: breakoutNames.slice(
      rowCount,
      rowCount + definition.columns.length,
    ),
    values: aggregationNames,
  };
}

/** The name of the result column an item produces, or `null` when the summary doesn't build. */
export function getItemColumnName(
  summaryQuery: Lib.Query | null,
  stageIndex: number,
  definition: SummaryDefinition,
  itemId: string,
): string | null {
  if (summaryQuery == null) {
    return null;
  }
  const { breakoutNames, aggregationNames } = getResultColumnNames(
    summaryQuery,
    stageIndex,
  );
  const dimensionIndex = [...definition.rows, ...definition.columns].findIndex(
    ({ id }) => id === itemId,
  );
  if (dimensionIndex >= 0) {
    return breakoutNames[dimensionIndex] ?? null;
  }
  const valueIndex = definition.values.findIndex(({ id }) => id === itemId);
  return valueIndex >= 0 ? (aggregationNames[valueIndex] ?? null) : null;
}

export function canDropOnWell(
  item: SummaryDragItem,
  wellId: SummaryWellId,
  definition: SummaryDefinition,
): boolean {
  switch (item.kind) {
    case "column":
      return true;
    case "metric":
    case "count":
      return wellId === "values";
    case "chip": {
      if (item.wellId === wellId) {
        return false;
      }
      // custom columns group but can't be aggregated, and custom aggregations can't group
      const dimension = findDimension(definition, item.itemId);
      if (dimension != null) {
        return wellId !== "values" || "column" in dimension;
      }
      if (wellId === "values") {
        return true;
      }
      const value = definition.values.find(({ id }) => id === item.itemId);
      return value == null || value.type === "column";
    }
  }
}

function createItemId() {
  return _.uniqueId("summary-item-");
}

export function findDimension(
  definition: SummaryDefinition,
  itemId: string,
): SummaryDimension | null {
  return (
    [...definition.rows, ...definition.columns].find(
      ({ id }) => id === itemId,
    ) ?? null
  );
}

function withoutDimensionColumn(
  base: SummaryBase,
  definition: SummaryDefinition,
  column: Lib.ColumnMetadata,
): SummaryDefinition {
  const columnKey = getItemKey(base, column);
  const isOtherColumn = (dimension: SummaryDimension) =>
    !("column" in dimension) ||
    getItemKey(base, dimension.column) !== columnKey;
  return {
    ...definition,
    rows: definition.rows.filter(isOtherColumn),
    columns: definition.columns.filter(isOtherColumn),
  };
}

function addDimension(
  base: SummaryBase,
  definition: SummaryDefinition,
  wellId: SummaryDimensionWellId,
  column: Lib.ColumnMetadata,
): SummaryDefinition {
  // a column can only group the pivot once, so dropping it moves it
  const nextDefinition = withoutDimensionColumn(base, definition, column);
  return {
    ...nextDefinition,
    [wellId]: [...nextDefinition[wellId], { id: createItemId(), column }],
  };
}

function addColumnValue(
  base: SummaryBase,
  definition: SummaryDefinition,
  column: Lib.ColumnMetadata,
): SummaryDefinition {
  const operatorShortName = getDefaultOperatorShortName(base, column);
  if (operatorShortName == null) {
    return definition;
  }
  return {
    ...definition,
    values: [
      ...definition.values,
      { id: createItemId(), type: "column", column, operatorShortName },
    ],
  };
}

export function addMetricValue(
  base: SummaryBase,
  definition: SummaryDefinition,
  metric: Lib.MetricMetadata,
): SummaryDefinition {
  const metricKey = getItemKey(base, metric);
  const hasMetric = definition.values.some(
    (value) =>
      value.type === "metric" && getItemKey(base, value.metric) === metricKey,
  );
  if (hasMetric) {
    return definition;
  }
  return {
    ...definition,
    values: [
      ...definition.values,
      { id: createItemId(), type: "metric", metric },
    ],
  };
}

export function addMeasureValue(
  base: SummaryBase,
  definition: SummaryDefinition,
  measure: Lib.MeasureMetadata,
): SummaryDefinition {
  const measureKey = getItemKey(base, measure);
  const hasMeasure = definition.values.some(
    (value) =>
      value.type === "measure" &&
      getItemKey(base, value.measure) === measureKey,
  );
  if (hasMeasure) {
    return definition;
  }
  return {
    ...definition,
    values: [
      ...definition.values,
      { id: createItemId(), type: "measure", measure },
    ],
  };
}

export function addCountValue(
  definition: SummaryDefinition,
): SummaryDefinition {
  if (definition.values.some((value) => value.type === "count")) {
    return definition;
  }
  return {
    ...definition,
    values: [...definition.values, { id: createItemId(), type: "count" }],
  };
}

export function addExpressionDimension(
  definition: SummaryDefinition,
  wellId: SummaryDimensionWellId,
  expression: SummaryExpression,
): SummaryDefinition {
  return {
    ...definition,
    [wellId]: [...definition[wellId], { id: createItemId(), expression }],
  };
}

export function addExpressionValue(
  definition: SummaryDefinition,
  expression: SummaryExpression,
): SummaryDefinition {
  return {
    ...definition,
    values: [
      ...definition.values,
      { id: createItemId(), type: "expression", expression },
    ],
  };
}

/** Replaces the item `itemId` with a custom expression, in place, e.g. after editing it as a formula. */
export function replaceWithExpression(
  definition: SummaryDefinition,
  itemId: string,
  expression: SummaryExpression,
): SummaryDefinition {
  const replaceDimension = (dimension: SummaryDimension): SummaryDimension =>
    dimension.id === itemId ? { id: itemId, expression } : dimension;
  return {
    rows: definition.rows.map(replaceDimension),
    columns: definition.columns.map(replaceDimension),
    values: definition.values.map((value) =>
      value.id === itemId
        ? { id: itemId, type: "expression", expression }
        : value,
    ),
  };
}

/**
 * The clause an item's formula is written from when editing it: the expression itself, or the
 * aggregation a count or column value stands for. `null` for items that aren't formulas (metrics, columns).
 */
export function getFormulaClause(
  base: SummaryBase,
  definition: SummaryDefinition,
  itemId: string,
): Lib.Expressionable | null {
  const dimension = findDimension(definition, itemId);
  if (dimension != null) {
    return "expression" in dimension ? dimension.expression.clause : null;
  }
  const value = definition.values.find(({ id }) => id === itemId);
  if (value == null || value.type === "metric" || value.type === "measure") {
    return null;
  }
  return value.type === "expression"
    ? value.expression.clause
    : getOperatorClause(base, value);
}

export function getFormulaColumns(
  { query, stageIndex }: SummaryBase,
  expressionMode: SummaryExpressionMode,
): Lib.ColumnMetadata[] {
  return expressionMode === "aggregation"
    ? Lib.aggregableColumns(query, stageIndex)
    : Lib.expressionableColumns(query, stageIndex);
}

export function getFormulaMetrics(
  { query, stageIndex }: SummaryBase,
  expressionMode: SummaryExpressionMode,
): Lib.MetricMetadata[] | undefined {
  return expressionMode === "aggregation"
    ? Lib.availableMetrics(query, stageIndex)
    : undefined;
}

/** Compiles a formula against the summary's query, with the error that keeps it from compiling, if any. */
export function compileFormula(
  base: SummaryBase,
  database: Database | undefined,
  expressionMode: SummaryExpressionMode,
  source: string,
) {
  return diagnoseAndCompile({
    source,
    expressionMode,
    query: base.query,
    stageIndex: base.stageIndex,
    database,
    availableColumns: getFormulaColumns(base, expressionMode),
    availableMetrics: getFormulaMetrics(base, expressionMode),
  });
}

/** "Sum(Total) / Count": the name a formula's result gets when nobody names it. */
export function getDefaultFormulaName(source: string): string {
  const name = source
    .replace(/\[([^\]]*)\]?/g, "$1")
    .replace(/\s+/g, " ")
    .trim();
  return name.length > DEFAULT_FORMULA_NAME_MAX_LENGTH
    ? `${name.slice(0, DEFAULT_FORMULA_NAME_MAX_LENGTH - 1).trimEnd()}…`
    : name;
}

export function removeItem(
  definition: SummaryDefinition,
  itemId: string,
): SummaryDefinition {
  return {
    rows: definition.rows.filter(({ id }) => id !== itemId),
    columns: definition.columns.filter(({ id }) => id !== itemId),
    values: definition.values.filter(({ id }) => id !== itemId),
  };
}

export function changeValueOperator(
  definition: SummaryDefinition,
  itemId: string,
  operatorShortName: string,
): SummaryDefinition {
  return {
    ...definition,
    values: definition.values.map((value) =>
      value.id === itemId && value.type === "column"
        ? { ...value, operatorShortName }
        : value,
    ),
  };
}

function findChipColumn(
  definition: SummaryDefinition,
  itemId: string,
): Lib.ColumnMetadata | null {
  const dimension = findDimension(definition, itemId);
  if (dimension) {
    return "column" in dimension ? dimension.column : null;
  }
  const value = definition.values.find(({ id }) => id === itemId);
  return value?.type === "column" ? value.column : null;
}

/** Applies a drag-and-drop of `item` onto `wellId`; returns the definition unchanged for unsupported drops. */
export function dropOnWell(
  base: SummaryBase,
  definition: SummaryDefinition,
  item: SummaryDragItem,
  wellId: SummaryWellId,
): SummaryDefinition {
  if (!canDropOnWell(item, wellId, definition)) {
    return definition;
  }

  switch (item.kind) {
    case "column":
      return wellId === "values"
        ? addColumnValue(base, definition, item.column)
        : addDimension(base, definition, wellId, item.column);
    case "metric":
      return addMetricValue(base, definition, item.metric);
    case "count":
      return addCountValue(definition);
    case "chip": {
      const dimension = findDimension(definition, item.itemId);
      if (dimension != null && "expression" in dimension) {
        // custom columns move as they are, keeping their formula
        if (wellId === "values") {
          return definition;
        }
        const remainingDefinition = removeItem(definition, item.itemId);
        return {
          ...remainingDefinition,
          [wellId]: [...remainingDefinition[wellId], dimension],
        };
      }
      const column = findChipColumn(definition, item.itemId);
      if (column == null) {
        return definition;
      }
      const remainingDefinition = removeItem(definition, item.itemId);
      return wellId === "values"
        ? addColumnValue(base, remainingDefinition, column)
        : addDimension(base, remainingDefinition, wellId, column);
    }
  }
}

export function isSummaryDragItem(value: unknown): value is SummaryDragItem {
  return (
    typeof value === "object" &&
    value != null &&
    "kind" in value &&
    (value.kind === "column" ||
      value.kind === "metric" ||
      value.kind === "count" ||
      value.kind === "chip")
  );
}
