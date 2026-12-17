import { DATE_PICKER_TRUNCATION_UNITS } from "metabase/querying/common/constants";
import type {
  DatePickerTruncationUnit,
  RelativeDatePickerValue,
} from "metabase/querying/common/types";
import { TYPE } from "metabase-lib/v1/types/constants";
import { isa } from "metabase-lib/v1/types/utils/isa";
import type {
  Field,
  Table,
  TableRequiredFilterDefault,
  TableRequiredFilterDefaultUnit,
} from "metabase-types/api";

export type RequiredFieldOffReason = "inactive" | "sensitive" | "retired";

export type RequiredFieldState =
  | { type: "none" }
  // the stored field is not in the table and its fetch has not answered
  | { type: "unresolved" }
  | { type: "on"; field: Field }
  | { type: "off"; field: Field; reason: RequiredFieldOffReason };

/**
 * The state of the table's required field. `inactiveField` is the stored
 * field fetched on its own, because the table leaves inactive fields out.
 */
export function getRequiredFieldState(
  table: Table,
  inactiveField: Field | undefined,
): RequiredFieldState {
  const fieldId = table.required_filter_field_id;
  if (fieldId == null) {
    return { type: "none" };
  }

  const tableField = table.fields?.find((field) => field.id === fieldId);
  const field = tableField ?? inactiveField;
  if (field == null) {
    return { type: "unresolved" };
  }

  const reason =
    getOffReason(field) ?? (tableField == null ? "inactive" : undefined);
  return reason == null
    ? { type: "on", field }
    : { type: "off", field, reason };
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
  return (table.fields ?? []).filter((field) => getOffReason(field) == null);
}

/** Whether the field can take a default value: a date or a datetime. */
export function hasDefaultValue(field: Field): boolean {
  return isa(field.effective_type, TYPE.HasDate);
}

function isPickerUnit(
  unit: TableRequiredFilterDefaultUnit,
): unit is DatePickerTruncationUnit {
  return DATE_PICKER_TRUNCATION_UNITS.some((pickerUnit) => pickerUnit === unit);
}

/**
 * The stored default as the date picker's value, or `undefined` when it uses
 * a unit the picker does not offer.
 */
export function getPickerValue(
  value: TableRequiredFilterDefault,
): RelativeDatePickerValue | undefined {
  const { unit, offset_value, offset_unit, include_current } = value;
  if (
    !isPickerUnit(unit) ||
    (offset_unit != null && !isPickerUnit(offset_unit))
  ) {
    return undefined;
  }

  return {
    type: "relative",
    value: value.value,
    unit,
    ...(offset_value != null &&
      offset_unit != null && {
        offsetValue: offset_value,
        offsetUnit: offset_unit,
      }),
    ...(include_current != null && {
      options: { includeCurrent: include_current },
    }),
  };
}

/**
 * The date picker's value as a stored default. The server rejects
 * `include_current` together with an offset, so an offset drops it.
 */
export function getStoredDefault(
  value: RelativeDatePickerValue,
): TableRequiredFilterDefault {
  const { offsetValue, offsetUnit, options } = value;
  const hasOffset = offsetValue != null && offsetUnit != null;

  return {
    type: "relative-date",
    value: value.value,
    unit: value.unit,
    ...(hasOffset && { offset_value: offsetValue, offset_unit: offsetUnit }),
    ...(!hasOffset && options?.includeCurrent && { include_current: true }),
  };
}
