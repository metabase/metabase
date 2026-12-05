import { match } from "ts-pattern";
import { t } from "ttag";
import _ from "underscore";

import type {
  HttpActionListItemType,
  HttpActionParameter,
  HttpActionScalarParameter,
  HttpParameterListValue,
} from "metabase-types/api";

import { isListItemOfType } from "../../utils";

export type HttpActionParameterType = HttpActionParameter["type"];

type HttpActionLimitFields = {
  min?: number;
  max?: number;
  max_length?: number;
  values?: string[];
};

/** Every field the items of a list of any item type can have. */
type HttpActionListItemFields = HttpActionLimitFields & {
  type: HttpActionListItemType;
};

/** Every field a parameter of any type can have. */
export type HttpActionParameterFields = HttpActionLimitFields & {
  slug: string;
  type: HttpActionParameterType;
  name?: string;
  description?: string | null;
  required?: boolean;
  hidden?: boolean;
  default?: string | number | boolean | HttpParameterListValue;
  /** Changes to a list's items, merged into its items as `changes` are into the parameter. */
  items?: Partial<HttpActionListItemFields>;
  min_items?: number;
  max_items?: number;
};

const LIST_ITEM_TYPES: readonly HttpActionListItemType[] = [
  "string",
  "integer",
  "number",
  "date",
  "datetime",
  "enum",
];

/**
 * The keys a parameter of each type has besides those of every parameter, its default and a list's items, which have
 * the keys of their own type.
 */
const TYPE_KEYS: Record<HttpActionParameterType, readonly string[]> = {
  string: ["max_length"],
  integer: ["min", "max"],
  number: ["min", "max"],
  boolean: [],
  date: [],
  datetime: [],
  enum: ["values"],
  list: ["min_items", "max_items"],
};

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
          value.every((item) => isListItemOfType(item, items.type)))
      : isScalarOfType(value, fields.type);
  // the table keeps exactly the keys of `fields.type`, which TypeScript can't follow through a lookup
  return {
    ...pickTypeKeys(fields, SHARED_KEYS),
    ...(items !== undefined ? { items } : {}),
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
    .with("list", () => false)
    .exhaustive();
}

/** The item type of a list of what a parameter of `type` holds. There are no boolean items, so a boolean's is text. */
function getListItemType(
  type: HttpActionScalarParameter["type"],
): HttpActionListItemType {
  return type === "boolean" ? "string" : type;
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
    { value: "list", label: t`List` },
  ];
}

export function getListItemTypeOptions(): {
  value: HttpActionListItemType;
  label: string;
}[] {
  return LIST_ITEM_TYPES.map((value) => ({
    value,
    label: getParameterTypeLabel(value),
  }));
}

export function getParameterTypeLabel(type: HttpActionParameterType): string {
  return (
    getParameterTypeOptions().find((option) => option.value === type)?.label ??
    type
  );
}
