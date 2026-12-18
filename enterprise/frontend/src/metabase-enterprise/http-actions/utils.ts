import { match } from "ts-pattern";
import { t } from "ttag";
import * as Yup from "yup";

import * as Errors from "metabase/utils/errors";
import type {
  HttpActionFailureCondition,
  HttpActionParameter,
  HttpParameterListValue,
  HttpService,
  IconName,
} from "metabase-types/api";

export const DEFAULT_TIMEOUT_MS = 10000;
export const MAX_CACHE_TTL_SECONDS = 3600;

// the widths of inputs that hold a short value, the same on every page that has one
export const SHORT_INPUT_WIDTH = "24rem";
export const NUMBER_INPUT_WIDTH = "12rem";

export function toIndentedJson(value: unknown): string {
  return JSON.stringify(value, null, 2);
}

/**
 * The tab of `tabs` that the optional `:tab` segment of a page's URL names: Definition without a segment, and undefined
 * for a segment that names none of them.
 */
export function getTabOfSegment<Tab extends string>(
  segment: string | undefined,
  tabs: readonly Tab[],
): Tab | undefined {
  return tabs.find((tab) =>
    segment === undefined
      ? tab === "definition"
      : tab !== "definition" && tab === segment,
  );
}

export const HTTP_ACTION_ICON_NAME = "network" satisfies IconName;

export const HTTP_SERVICE_ICON_NAME = "globe" satisfies IconName;

/** The default that `service` lists for each of its variables that has one, by name. */
export function getVariableDefaults(
  service: HttpService,
): ReadonlyMap<string, string> {
  return new Map(
    (service.variables ?? []).flatMap(
      ({ name, default: value }): [string, string][] =>
        value !== undefined ? [[name, value]] : [],
    ),
  );
}

const IDENTIFIER = /^[A-Za-z][A-Za-z0-9_]*$/;

/** A name of a secret or a variable: a letter, then letters, digits and underscores. */
export const getHttpRequestNameSchema = () =>
  Yup.string()
    .required(Errors.required)
    .test(
      "is-identifier",
      () =>
        t`A name starts with a letter and holds only letters, digits and underscores.`,
      (value) => value === undefined || IDENTIFIER.test(value),
    );

/** The origins in `text`, one per line, trimmed, without blank lines. */
export function parseOrigins(text: string): string[] {
  return text
    .split("\n")
    .map((origin) => origin.trim())
    .filter((origin) => origin !== "");
}

export type HttpParameterType = HttpActionParameter["type"];

/**
 * A value as its input reports it: a number input's text that isn't a number yet, such as `1.` or `-`, stays as text,
 * as does an item of a list of numbers that isn't one.
 */
export type HttpParameterValue =
  | string
  | number
  | boolean
  | HttpParameterListValue;

/** The `failure_when` of an action with a `graphql` body that sets none. */
export const GRAPHQL_DEFAULT_FAILURE_WHEN: readonly HttpActionFailureCondition[] =
  [{ path: "errors" }];

/** The `error_message` of an action with a `graphql` body that sets none. */
export const GRAPHQL_DEFAULT_ERROR_MESSAGE = "errors[0].message";

/** `condition` in words: `ok equals false`. */
export function getFailureConditionLabel(
  condition: HttpActionFailureCondition,
): string {
  const { path } = condition;
  if ("absent" in condition) {
    return t`${path} is missing or null`;
  }
  if ("equals" in condition) {
    const value = JSON.stringify(condition.equals);
    return t`${path} equals ${value}`;
  }
  return t`${path} has a value`;
}

/**
 * Whether `value` is a value of a parameter, or of a list item, of `type`. An enum's values and a list's items are the
 * server's to check.
 */
export function isValueOfType(
  value: unknown,
  type: HttpParameterType,
): boolean {
  return match(type)
    .with("string", "date", "datetime", "enum", () => typeof value === "string")
    .with("integer", () => Number.isInteger(value))
    .with("number", () => Number.isFinite(value))
    .with("boolean", () => typeof value === "boolean")
    .with("list", () => Array.isArray(value))
    .exhaustive();
}
