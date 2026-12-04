import { match } from "ts-pattern";
import { t } from "ttag";

import type { HttpActionParameter } from "metabase-types/api";

export type HttpParameterType = HttpActionParameter["type"];

export type HttpParameterValue = string | number | boolean;

export type HttpParameterLimits = {
  min?: number;
  max?: number;
  max_length?: number;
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

export function getParameterLimits(
  parameter: HttpActionParameter,
): HttpParameterLimits {
  return match(parameter)
    .with({ type: "integer" }, { type: "number" }, ({ min, max }) => ({
      min,
      max,
    }))
    .with({ type: "string" }, ({ max_length }) => ({ max_length }))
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
