import { t } from "ttag";

import type { RelativeDatePickerValue } from "metabase/querying/common/types";
import { isDatePickerTruncationUnit } from "metabase/querying/filters/utils/dates";
import * as Lib from "metabase-lib";
import { TYPE } from "metabase-lib/v1/types/constants";
import { isa } from "metabase-lib/v1/types/utils/isa";
import type {
  Field,
  Table,
  TableRequiredFilterDefault,
  TableRequiredFilterDefaultOptions,
} from "metabase-types/api";
import {
  isTableRequiredFilterDefaultArg,
  isTableRequiredFilterDefaultOperator,
} from "metabase-types/guards";

export type RequiredFieldOffReason = "inactive" | "sensitive" | "retired";

export type RequiredFieldState =
  | { type: "none" }
  | { type: "loading" }
  | { type: "error"; error: unknown }
  | { type: "on"; field: Field }
  | { type: "off"; field: Field; reason: RequiredFieldOffReason };

export type TableFieldQueryContext = {
  query: Lib.Query;
  column: Lib.ColumnMetadata;
};

type MissingFieldQueryState = {
  data?: Field;
  error?: unknown;
};

/**
 * The state of the table's required field. `missingFieldQuery` holds the
 * result of fetching the stored field on its own when `table.fields` omits it
 * (for example, when the field is inactive).
 */
export function getRequiredFieldState(
  table: Table,
  missingFieldQuery?: MissingFieldQueryState,
): RequiredFieldState {
  const fieldId = table.required_filter_field_id;
  if (fieldId == null) {
    return { type: "none" };
  }

  const tableField = table.fields?.find((field) => field.id === fieldId);
  if (tableField !== undefined) {
    const reason = getOffReason(tableField);
    return reason === undefined
      ? { type: "on", field: tableField }
      : { type: "off", field: tableField, reason };
  }

  if (missingFieldQuery?.data !== undefined) {
    const field = missingFieldQuery.data;
    const reason = getOffReason(field) ?? "inactive";
    return { type: "off", field, reason };
  }

  if (missingFieldQuery?.error != null) {
    return { type: "error", error: missingFieldQuery.error };
  }

  return { type: "loading" };
}

function getOffReason(field: Field): RequiredFieldOffReason | undefined {
  if (!field.active) {
    return "inactive";
  }
  if (
    field.visibility_type === "sensitive" ||
    field.visibility_type === "retired"
  ) {
    return field.visibility_type;
  }
  return undefined;
}

export function getSelectableFields(table: Table): Field[] {
  return (table.fields ?? []).filter(
    (field) => getOffReason(field) === undefined,
  );
}

/** Whether the field uses the relative-date picker (a date or a datetime). */
export function isRelativeDateField(field: Field): boolean {
  return isa(field.effective_type, TYPE.HasDate);
}

/** Whether a stored default uses a relative-date operator. */
export function isRelativeDateDefault(
  value: TableRequiredFilterDefault,
): boolean {
  return (
    value.operator === "time-interval" ||
    value.operator === "relative-time-interval"
  );
}

/**
 * Whether changing the required field from `currentField` to `nextField` can
 * keep `currentDefault` (both are date fields and the default is relative).
 */
export function canKeepRelativeDateDefault(
  currentField: Field | undefined,
  nextField: Field | null,
  currentDefault: TableRequiredFilterDefault | null | undefined,
): boolean {
  return (
    nextField !== null &&
    currentField !== undefined &&
    isRelativeDateField(currentField) &&
    isRelativeDateField(nextField) &&
    currentDefault != null &&
    isRelativeDateDefault(currentDefault)
  );
}

/**
 * Builds the `metabase-lib` query and column metadata for a table field, or
 * `undefined` when the metadata provider has not hydrated them yet.
 */
export function getTableFieldQueryContext(
  table: Table,
  field: Field,
  metadataProvider: Lib.MetadataProvider,
): TableFieldQueryContext | undefined {
  const tableMetadata = Lib.tableOrCardMetadata(metadataProvider, table.id);
  const column = Lib.fieldMetadata(metadataProvider, field.id);
  if (tableMetadata == null || column == null) {
    return undefined;
  }

  const query = Lib.queryFromTableOrCardMetadata(
    metadataProvider,
    tableMetadata,
  );
  return { query, column };
}

/**
 * Human-readable label for a stored required-filter default, formatted via
 * `metabase-lib` for all field types.
 */
export function getDefaultValueDisplayName(
  value: TableRequiredFilterDefault,
  context?: TableFieldQueryContext,
): string {
  if (context === undefined) {
    return t`Unavailable default`;
  }

  const clause = Lib.requiredFilterDefaultClause(context.column, value);
  return clause !== null
    ? Lib.displayInfo(context.query, 0, clause).displayName
    : t`Unavailable default`;
}

/**
 * The stored default as the relative-date picker's value, or `undefined` when
 * it is not a relative-date default or uses a unit the picker does not offer.
 */
export function getPickerValue(
  value: TableRequiredFilterDefault,
  context: TableFieldQueryContext,
): RelativeDatePickerValue | undefined {
  const clause = Lib.requiredFilterDefaultClause(context.column, value);
  if (clause === null) {
    return undefined;
  }

  const parts = Lib.relativeDateFilterParts(context.query, 0, clause);
  if (parts == null || !isDatePickerTruncationUnit(parts.unit)) {
    return undefined;
  }

  if (parts.offsetValue != null && parts.offsetUnit != null) {
    if (!isDatePickerTruncationUnit(parts.offsetUnit)) {
      return undefined;
    }

    return {
      type: "relative",
      value: parts.value,
      unit: parts.unit,
      offsetValue: parts.offsetValue,
      offsetUnit: parts.offsetUnit,
    };
  }

  return {
    type: "relative",
    value: parts.value,
    unit: parts.unit,
    ...(parts.options?.includeCurrent !== undefined && {
      options: { includeCurrent: parts.options.includeCurrent },
    }),
  };
}

/**
 * The relative-date picker's value as a stored default. The server rejects
 * `include-current` together with an offset, so an offset uses `relative-time-interval`.
 */
export function getStoredDefault(
  value: RelativeDatePickerValue,
): TableRequiredFilterDefault {
  const { offsetValue, offsetUnit, options } = value;
  if (offsetValue !== undefined && offsetUnit !== undefined) {
    return {
      type: "filter",
      operator: "relative-time-interval",
      args: [value.value, value.unit, offsetValue, offsetUnit],
    };
  }

  return {
    type: "filter",
    operator: "time-interval",
    args: [value.value, value.unit],
    ...(options?.includeCurrent && {
      options: { "include-current": true },
    }),
  };
}

/**
 * Extracts a storable single-column required-filter default from a `FilterPicker`
 * MBQL clause, or `null` when the clause uses an unsupported operator, non-scalar
 * args, or does not fit the column.
 */
export function getStoredFilterDefault(
  query: Lib.Query,
  stageIndex: number,
  clause: Lib.ExpressionClause,
): TableRequiredFilterDefault | null {
  const parts = Lib.expressionParts(query, stageIndex, clause);
  if (!isTableRequiredFilterDefaultOperator(parts.operator)) {
    return null;
  }

  const [columnArg, ...rawArgs] = parts.args;
  if (!Lib.isColumnMetadata(columnArg)) {
    return null;
  }

  if (!rawArgs.every(isTableRequiredFilterDefaultArg)) {
    return null;
  }

  const options: TableRequiredFilterDefaultOptions = {};
  if (typeof parts.options["include-current"] === "boolean") {
    options["include-current"] = parts.options["include-current"];
  }
  if (typeof parts.options["case-sensitive"] === "boolean") {
    options["case-sensitive"] = parts.options["case-sensitive"];
  }

  const candidate: TableRequiredFilterDefault = {
    type: "filter",
    operator: parts.operator,
    args: rawArgs,
    ...(Object.keys(options).length > 0 && { options }),
  };

  if (Lib.requiredFilterDefaultClause(columnArg, candidate) === null) {
    return null;
  }

  return candidate;
}
