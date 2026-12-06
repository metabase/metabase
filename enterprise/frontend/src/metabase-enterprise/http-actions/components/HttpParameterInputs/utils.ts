import { t } from "ttag";
import _ from "underscore";

import type { TextInputProps } from "metabase/ui";
import type {
  HttpActionListItemType,
  HttpActionParameter,
  HttpActionProviderListItems,
  HttpActionProviderParameter,
  HttpParameterListValue,
} from "metabase-types/api";

/** For inputs in a row: a description goes under its input, so the inputs line up whichever of them has one. */
export const INLINE_INPUT_WRAPPER_ORDER: TextInputProps["inputWrapperOrder"] = [
  "label",
  "input",
  "description",
  "error",
];

/** The server's cap on a string parameter that sets no maximum length. */
export const DEFAULT_MAX_STRING_LENGTH = 65536;

/** The server's cap on a list parameter that sets no maximum number of items. */
export const DEFAULT_MAX_LIST_ITEMS = 100;

export type HttpParameterType = HttpActionParameter["type"];

/** A value as its input reports it: a number item of a list that isn't one stays as its text, so it can be shown. */
export type HttpParameterValue =
  | string
  | number
  | boolean
  | HttpParameterListValue;

/** Every field a parameter of any type can have. */
export type HttpActionParameterFields = Omit<
  HttpActionProviderParameter,
  "items"
> & {
  slug: string;
  type: HttpParameterType;
  /** A list's items. In changes, those of their fields that change, merged into them as `changes` are into it. */
  items?: HttpActionProviderListItems & { type?: HttpActionListItemType };
};

export type HttpParameterLimits = Pick<
  HttpActionProviderParameter,
  "min" | "max" | "max_length" | "min_items" | "max_items"
>;

export type HttpParameterLimitField = keyof HttpParameterLimits;

/** The limits a parameter of each type can have. */
export const LIMIT_FIELDS: Record<
  HttpParameterType,
  readonly HttpParameterLimitField[]
> = {
  string: ["max_length"],
  integer: ["min", "max"],
  number: ["min", "max"],
  boolean: [],
  date: [],
  datetime: [],
  enum: [],
  list: ["min_items", "max_items"],
};

export function getBooleanOptions() {
  return [
    { value: "true", label: t`True` },
    { value: "false", label: t`False` },
  ];
}

/** The limits of a parameter, or of the items of a list, that its type has. */
export function getParameterLimits(
  parameter: Pick<HttpActionParameterFields, "type" | HttpParameterLimitField>,
): HttpParameterLimits {
  return _.pick(parameter, ...LIMIT_FIELDS[parameter.type]);
}

/** `text`, or undefined for an input that has been cleared. */
export function getTextOrUndefined(text: string): string | undefined {
  return text === "" ? undefined : text;
}
