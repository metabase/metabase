import { t } from "ttag";
import _ from "underscore";

import type { HttpActionParameter } from "metabase-types/api";

/** The server's cap on a string parameter that sets no maximum length. */
export const DEFAULT_MAX_STRING_LENGTH = 65536;

export type HttpParameterType = HttpActionParameter["type"];

export type HttpParameterValue = string | number | boolean;

/** The fields a parameter of some type can have, each optional. */
type HttpParameterOptionalFields = {
  name?: string;
  description?: string | null;
  required?: boolean;
  hidden?: boolean;
  default?: HttpParameterValue;
  min?: number;
  max?: number;
  max_length?: number;
  values?: string[];
};

/** Every field a parameter of any type can have. */
export type HttpActionParameterFields = HttpParameterOptionalFields & {
  slug: string;
  type: HttpParameterType;
};

export type HttpParameterLimits = Pick<
  HttpParameterOptionalFields,
  "min" | "max" | "max_length"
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
};

export function getBooleanOptions() {
  return [
    { value: "true", label: t`True` },
    { value: "false", label: t`False` },
  ];
}

/** The limits of a parameter that its type has. */
export function getParameterLimits(
  parameter: Pick<HttpActionParameterFields, "type" | HttpParameterLimitField>,
): HttpParameterLimits {
  return _.pick(parameter, ...LIMIT_FIELDS[parameter.type]);
}

/** `text`, or undefined for an input that has been cleared. */
export function getTextOrUndefined(text: string): string | undefined {
  return text === "" ? undefined : text;
}
