import { t } from "ttag";
import _ from "underscore";

import type {
  HttpActionParameter,
  HttpActionProviderParameter,
} from "metabase-types/api";

import { isValueOfType } from "../../utils";
import type { HttpParameterType } from "../HttpParameterInputs";

/** Every field a parameter of any type can have. */
export type HttpActionParameterFields = HttpActionProviderParameter & {
  slug: string;
  type: HttpParameterType;
};

/** The keys a parameter of each type has besides those of every parameter and its default. */
const TYPE_KEYS: Record<HttpParameterType, readonly string[]> = {
  string: ["max_length"],
  integer: ["min", "max"],
  number: ["min", "max"],
  boolean: [],
  date: [],
  datetime: [],
  enum: ["values"],
};

const SHARED_KEYS = ["slug", "name", "description", "required", "hidden"];

/**
 * `parameter` with `changes`, as a parameter of its new type: without the fields that type doesn't have or a default
 * that isn't of the type. A change to undefined leaves the field out, and the fields `changes` doesn't name stay as
 * they are, so that a save writes them back as they're stored.
 */
export function updateHttpActionParameter(
  parameter: HttpActionParameter,
  changes: Partial<HttpActionParameterFields>,
): HttpActionParameter {
  const fields: HttpActionParameterFields = { ...parameter, ...changes };
  const value = fields.default;
  // NaN stands for text that isn't a number yet, which the errors refuse, so it stays where a number would
  const isDefaultKept = isValueOfType(
    Number.isNaN(value) ? 0 : value,
    fields.type,
  );
  // the table keeps exactly the keys of `fields.type`, which TypeScript can't follow through a lookup
  return {
    ...pickTypeKeys(fields, SHARED_KEYS),
    ...(isDefaultKept ? { default: value } : {}),
  } as HttpActionParameter;
}

/** Its type and the defined fields of `fields` that the type has, and `sharedKeys`; an enum always has values. */
function pickTypeKeys<T extends { type: HttpParameterType }>(
  fields: T,
  sharedKeys: readonly string[] = [],
) {
  const keys = [...sharedKeys, ...TYPE_KEYS[fields.type]];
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
  ];
}

export function getParameterTypeLabel(type: HttpParameterType): string {
  return (
    getParameterTypeOptions().find((option) => option.value === type)?.label ??
    type
  );
}
