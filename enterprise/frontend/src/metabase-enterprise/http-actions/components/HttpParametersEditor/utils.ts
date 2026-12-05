import { match } from "ts-pattern";
import { t } from "ttag";
import _ from "underscore";

import type { HttpActionParameter } from "metabase-types/api";

export type HttpActionParameterType = HttpActionParameter["type"];

type HttpActionLimitFields = {
  min?: number;
  max?: number;
  max_length?: number;
  values?: string[];
};

/** Every field a parameter of any type can have. */
export type HttpActionParameterFields = HttpActionLimitFields & {
  slug: string;
  type: HttpActionParameterType;
  name?: string;
  description?: string | null;
  required?: boolean;
  hidden?: boolean;
  default?: string | number | boolean;
};

/** The keys a parameter of each type has besides those of every parameter and its default. */
const TYPE_KEYS: Record<HttpActionParameterType, readonly string[]> = {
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
  const isDefaultKept = isScalarOfType(value, fields.type);
  // the table keeps exactly the keys of `fields.type`, which TypeScript can't follow through a lookup
  return {
    ...pickTypeKeys(fields, SHARED_KEYS),
    ...(isDefaultKept ? { default: value } : {}),
  } as HttpActionParameter;
}

/** Its type and the defined fields of `fields` that the type has, and `sharedKeys`; an enum always has values. */
function pickTypeKeys<T extends { type: HttpActionParameterType }>(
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

/** Whether `value` is a default of a scalar of `type`. NaN stands for text that isn't a number yet, which the errors refuse. */
function isScalarOfType(
  value: HttpActionParameterFields["default"],
  type: HttpActionParameterType,
): boolean {
  return match(type)
    .with("string", "date", "datetime", "enum", () => typeof value === "string")
    .with(
      "integer",
      () =>
        typeof value === "number" &&
        (Number.isInteger(value) || Number.isNaN(value)),
    )
    .with("number", () => typeof value === "number")
    .with("boolean", () => typeof value === "boolean")
    .exhaustive();
}

export function getParameterTypeOptions(): {
  value: HttpActionParameterType;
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

export function getParameterTypeLabel(type: HttpActionParameterType): string {
  return (
    getParameterTypeOptions().find((option) => option.value === type)?.label ??
    type
  );
}
