import { match } from "ts-pattern";
import { t } from "ttag";

import type { TextInputProps } from "metabase/ui";
import type {
  HttpActionListItems,
  HttpActionParameter,
  HttpActionScalarParameter,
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

export type HttpParameterScalarType = HttpActionScalarParameter["type"];

export type HttpParameterValue = string | number | boolean;

export type HttpParameterLimits = {
  min?: number;
  max?: number;
  max_length?: number;
  min_items?: number;
  max_items?: number;
};

export type HttpParameterLimitField = keyof HttpParameterLimits;

export function getBooleanOptions() {
  return [
    { value: "true", label: t`True` },
    { value: "false", label: t`False` },
  ];
}

/** The boolean an option of [[getBooleanOptions]] stands for; undefined when none is chosen. */
export function parseBooleanOption(option: string | null): boolean | undefined {
  return option === null ? undefined : option === "true";
}

/** The limits of a parameter, or of the items of a list. */
export function getParameterLimits(
  parameter: HttpActionParameter | HttpActionListItems,
): HttpParameterLimits {
  return match(parameter)
    .with({ type: "integer" }, { type: "number" }, ({ min, max }) => ({
      min,
      max,
    }))
    .with({ type: "string" }, ({ max_length }) => ({ max_length }))
    .with({ type: "list" }, ({ min_items, max_items }) => ({
      min_items,
      max_items,
    }))
    .otherwise(() => ({}));
}

export function getDateFormatHint(type: HttpParameterType): string | undefined {
  return match(type)
    .with("date", () => t`As an ISO 8601 date: 2026-01-31.`)
    .with(
      "datetime",
      () => t`As an ISO 8601 date and time: 2026-01-31T09:00:00.`,
    )
    .otherwise(() => undefined);
}

/** `text`, or undefined for an input that has been cleared. */
export function getTextOrUndefined(text: string): string | undefined {
  return text === "" ? undefined : text;
}
