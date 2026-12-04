import { match } from "ts-pattern";
import { t } from "ttag";

import type {
  HttpActionListItemType,
  HttpActionListItems,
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
  const { slug, name, description, required, hidden } = fields;
  const value = fields.default;
  const base = {
    slug,
    ...(name !== undefined ? { name } : {}),
    ...(description !== undefined ? { description } : {}),
    ...(required !== undefined ? { required } : {}),
    ...(hidden !== undefined ? { hidden } : {}),
  };
  const stringDefault = typeof value === "string" ? { default: value } : {};

  return match(fields.type)
    .with("string", (type) => ({
      ...base,
      type,
      ...stringDefault,
      ...getMaxLength(fields),
    }))
    .with("integer", (type) => ({
      ...base,
      type,
      // NaN stands for text that isn't a number yet, which the errors refuse
      ...(typeof value === "number" &&
      (Number.isInteger(value) || Number.isNaN(value))
        ? { default: value }
        : {}),
      ...getMinMax(fields),
    }))
    .with("number", (type) => ({
      ...base,
      type,
      ...(typeof value === "number" ? { default: value } : {}),
      ...getMinMax(fields),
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
    .with("list", (type) => {
      const items = getListItems({
        ...(parameter.type === "list"
          ? parameter.items
          : { ...fields, type: getListItemType(parameter.type) }),
        ...changes.items,
      });
      // while the item type stays, the default keeps text that a number item's input couldn't convert, which the
      // errors refuse
      const isItemTypeKept =
        parameter.type === "list" && parameter.items.type === items.type;
      return {
        ...base,
        type,
        items,
        ...(fields.min_items !== undefined
          ? { min_items: fields.min_items }
          : {}),
        ...(fields.max_items !== undefined
          ? { max_items: fields.max_items }
          : {}),
        ...(Array.isArray(value) &&
        (isItemTypeKept ||
          value.every((item) => isListItemOfType(item, items.type)))
          ? { default: value }
          : {}),
      };
    })
    .exhaustive();
}

function getMaxLength({ max_length }: HttpActionLimitFields) {
  return max_length !== undefined ? { max_length } : {};
}

function getMinMax({ min, max }: HttpActionLimitFields) {
  return {
    ...(min !== undefined ? { min } : {}),
    ...(max !== undefined ? { max } : {}),
  };
}

/** The item type of a list of what a parameter of `type` holds. There are no boolean items, so a boolean's is text. */
function getListItemType(
  type: HttpActionScalarParameter["type"],
): HttpActionListItemType {
  return type === "boolean" ? "string" : type;
}

function getListItems(fields: HttpActionListItemFields): HttpActionListItems {
  return match(fields.type)
    .with("string", (type) => ({ type, ...getMaxLength(fields) }))
    .with("integer", "number", (type) => ({ type, ...getMinMax(fields) }))
    .with("date", "datetime", (type) => ({ type }))
    .with("enum", (type) => ({ type, values: fields.values ?? [] }))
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
