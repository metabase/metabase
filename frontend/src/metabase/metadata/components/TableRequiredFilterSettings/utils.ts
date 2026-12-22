import { c, t } from "ttag";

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
  isTableRequiredFilterDefaultUnit,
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

type InactiveFieldQueryState = {
  data?: Field;
  error?: unknown;
};

/**
 * The state of the table's required field. `inactiveFieldQuery` holds the
 * result of fetching the stored field on its own, because the table leaves
 * inactive fields out.
 */
export function getRequiredFieldState(
  table: Table,
  inactiveFieldQuery?: InactiveFieldQueryState,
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

  if (inactiveFieldQuery?.data !== undefined) {
    const field = inactiveFieldQuery.data;
    const reason = getOffReason(field) ?? "inactive";
    return { type: "off", field, reason };
  }

  if (inactiveFieldQuery?.error != null) {
    return { type: "error", error: inactiveFieldQuery.error };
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

function parseRelativeDateDefault(value: TableRequiredFilterDefault) {
  if (!Array.isArray(value.args)) {
    return undefined;
  }

  const [amount, unit, offsetAmount, offsetUnit] = value.args;
  if (
    typeof amount !== "number" ||
    !Number.isInteger(amount) ||
    !isTableRequiredFilterDefaultUnit(unit)
  ) {
    return undefined;
  }

  if (value.operator === "time-interval" && value.args.length === 2) {
    return {
      operator: "time-interval" as const,
      amount,
      unit,
      includeCurrent: value.options?.["include-current"],
    };
  }

  if (
    value.operator === "relative-time-interval" &&
    value.args.length === 4 &&
    typeof offsetAmount === "number" &&
    Number.isInteger(offsetAmount) &&
    isTableRequiredFilterDefaultUnit(offsetUnit)
  ) {
    return {
      operator: "relative-time-interval" as const,
      amount,
      unit,
      offsetAmount,
      offsetUnit,
    };
  }

  return undefined;
}

/**
 * Human-readable label for a stored required-filter default, supporting both
 * relative-date defaults (including sub-minute units) and general filter defaults.
 */
export function getDefaultValueDisplayName(
  value: TableRequiredFilterDefault,
  context?: TableFieldQueryContext,
): string {
  const parsed = parseRelativeDateDefault(value);
  if (parsed?.operator === "time-interval") {
    return Lib.describeTemporalInterval(
      parsed.amount,
      parsed.unit,
      parsed.includeCurrent !== undefined
        ? { "include-current": parsed.includeCurrent }
        : undefined,
    );
  }
  if (parsed?.operator === "relative-time-interval") {
    const prefix = Lib.describeTemporalInterval(parsed.amount, parsed.unit);
    const suffix = Lib.describeRelativeDatetime(
      parsed.offsetAmount,
      parsed.offsetUnit,
    );
    return c(
      "{0} is a relative date interval and {1} is a relative date offset",
    ).t`${prefix}, ${suffix}`;
  }

  if (context !== undefined) {
    const clause = Lib.requiredFilterDefaultClause(context.column, value);
    if (clause !== null) {
      return Lib.displayInfo(context.query, 0, clause).displayName;
    }
  }

  return t`Unavailable default`;
}

/**
 * The stored default as the relative-date picker's value, or `undefined` when
 * it is not a relative-date default or uses a unit the picker does not offer.
 */
export function getPickerValue(
  value: TableRequiredFilterDefault,
): RelativeDatePickerValue | undefined {
  const parsed = parseRelativeDateDefault(value);
  if (parsed === undefined) {
    return undefined;
  }

  const { unit } = parsed;
  if (!isDatePickerTruncationUnit(unit)) {
    return undefined;
  }

  if (parsed.operator === "time-interval") {
    return {
      type: "relative",
      value: parsed.amount,
      unit,
      ...(parsed.includeCurrent !== undefined && {
        options: { includeCurrent: parsed.includeCurrent },
      }),
    };
  }

  const { offsetUnit } = parsed;
  if (!isDatePickerTruncationUnit(offsetUnit)) {
    return undefined;
  }

  return {
    type: "relative",
    value: parsed.amount,
    unit,
    offsetValue: parsed.offsetAmount,
    offsetUnit,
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
