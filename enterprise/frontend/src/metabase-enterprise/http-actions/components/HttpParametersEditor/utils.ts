import { t } from "ttag";
import _ from "underscore";

import type {
  HttpActionListItemType,
  HttpActionParameter,
  HttpActionScalarParameter,
} from "metabase-types/api";

import { isValueOfType } from "../../utils";
import {
  type HttpActionParameterFields,
  type HttpParameterType,
  LIMIT_FIELDS,
} from "../HttpParameterInputs";

const SHARED_KEYS = ["slug", "name", "description", "required", "hidden"];

/**
 * `parameter` with `changes`, as a parameter of its new type: without the fields that type doesn't have or a default
 * that isn't of the type. A change to undefined leaves the field out, and the fields `changes` doesn't name stay as
 * they are, so that a save writes them back as they're stored. A scalar that becomes a list gives it its type and
 * limits as its items, and items of another type keep only the limits that type has.
 */
export function updateHttpActionParameter(
  parameter: HttpActionParameter,
  changes: Partial<HttpActionParameterFields>,
): HttpActionParameter {
  const fields: HttpActionParameterFields = { ...parameter, ...changes };
  const items =
    fields.type === "list"
      ? pickTypeKeys({
          ...(parameter.type === "list"
            ? parameter.items
            : { ...fields, type: getListItemType(parameter.type) }),
          ...changes.items,
        })
      : undefined;
  // while a list's item type stays, its default keeps text that a number item's input couldn't convert, which the
  // errors refuse
  const isItemTypeKept =
    parameter.type === "list" && parameter.items.type === items?.type;
  const value = fields.default;
  const isDefaultKept =
    items !== undefined
      ? Array.isArray(value) &&
        (isItemTypeKept ||
          value.every((item) => isValueOfType(item, items.type)))
      : // NaN stands for text that isn't a number yet, which the errors refuse, so it stays where a number would
        isValueOfType(Number.isNaN(value) ? 0 : value, fields.type);
  // the keys picked are exactly those of `fields.type`, which TypeScript can't follow through a lookup
  return {
    ...pickTypeKeys(fields, SHARED_KEYS),
    ...(items !== undefined ? { items } : {}),
    ...(isDefaultKept ? { default: value } : {}),
  } as HttpActionParameter;
}

/** Its type and the defined fields of `fields` that the type has, and `sharedKeys`; an enum always has values. */
function pickTypeKeys<T extends { type: HttpParameterType }>(
  fields: T,
  sharedKeys: readonly string[] = [],
) {
  const keys = [
    ...sharedKeys,
    ...LIMIT_FIELDS[fields.type],
    ...(fields.type === "enum" ? ["values"] : []),
  ];
  const picked = _.pick(
    fields,
    (value, key) => value !== undefined && keys.includes(key),
  );
  return {
    ...(fields.type === "enum" ? { values: [] } : {}),
    ...picked,
    type: fields.type,
  };
}

/** The item type of a list of what a parameter of `type` holds. There are no boolean items, so a boolean's is text. */
function getListItemType(
  type: HttpActionScalarParameter["type"],
): HttpActionListItemType {
  return type === "boolean" ? "string" : type;
}

export function getParameterTypeOptions(): {
  value: HttpParameterType;
  label: string;
}[] {
  return [
    { value: "string", label: t`String` },
    { value: "integer", label: t`Integer` },
    { value: "number", label: t`Number` },
    { value: "boolean", label: t`Boolean` },
    { value: "date", label: t`Date` },
    { value: "datetime", label: t`Date and time` },
    { value: "enum", label: t`Enum` },
    { value: "list", label: t`List` },
  ];
}

export function getListItemTypeOptions() {
  return getParameterTypeOptions().filter(
    (option): option is { value: HttpActionListItemType; label: string } =>
      option.value !== "boolean" && option.value !== "list",
  );
}

export function getParameterTypeLabel(type: HttpParameterType): string {
  return (
    getParameterTypeOptions().find((option) => option.value === type)?.label ??
    type
  );
}
