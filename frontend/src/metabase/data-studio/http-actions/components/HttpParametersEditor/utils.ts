import { match } from "ts-pattern";
import { t } from "ttag";

import type { HttpActionParameter } from "metabase-types/api";

export type HttpActionParameterType = HttpActionParameter["type"];

/** Every field a parameter of any type can have. */
export type HttpActionParameterFields = {
  slug: string;
  type: HttpActionParameterType;
  name?: string;
  description?: string | null;
  required?: boolean;
  hidden?: boolean;
  default?: string | number | boolean;
  min?: number;
  max?: number;
  max_length?: number;
  values?: string[];
};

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
  const { slug, name, description, required, hidden } = fields;
  const value = fields.default;
  const base = {
    slug,
    ...(name !== undefined ? { name } : {}),
    ...(description !== undefined ? { description } : {}),
    ...(required !== undefined ? { required } : {}),
    ...(hidden !== undefined ? { hidden } : {}),
  };
  const limits = {
    ...(fields.min !== undefined ? { min: fields.min } : {}),
    ...(fields.max !== undefined ? { max: fields.max } : {}),
  };
  const stringDefault = typeof value === "string" ? { default: value } : {};

  return match(fields.type)
    .with("string", (type) => ({
      ...base,
      type,
      ...stringDefault,
      ...(fields.max_length !== undefined
        ? { max_length: fields.max_length }
        : {}),
    }))
    .with("integer", (type) => ({
      ...base,
      type,
      // NaN stands for text that isn't a number yet, which the errors refuse
      ...(typeof value === "number" &&
      (Number.isInteger(value) || Number.isNaN(value))
        ? { default: value }
        : {}),
      ...limits,
    }))
    .with("number", (type) => ({
      ...base,
      type,
      ...(typeof value === "number" ? { default: value } : {}),
      ...limits,
    }))
    .with("boolean", (type) => ({
      ...base,
      type,
      ...(typeof value === "boolean" ? { default: value } : {}),
    }))
    .with("date", "datetime", (type) => ({ ...base, type, ...stringDefault }))
    .with("enum", (type) => ({
      ...base,
      type,
      values: fields.values ?? [],
      ...stringDefault,
    }))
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
