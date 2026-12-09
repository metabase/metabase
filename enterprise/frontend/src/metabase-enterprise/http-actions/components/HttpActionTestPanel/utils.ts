import { P, match } from "ts-pattern";
import { t } from "ttag";
import _ from "underscore";

import { getErrorMessage } from "metabase/api/utils";
import type {
  ActionTestBody,
  ActionTestResult,
  HttpActionFailureCondition,
  HttpActionParameter,
  HttpActionTestParameters,
} from "metabase-types/api";
import { isObject } from "metabase-types/guards";

import {
  type HttpParameterValue,
  getFailureConditionLabel,
  isValueOfType,
  toIndentedJson,
} from "../../utils";

import type { HttpActionTestValues } from "./types";

/**
 * Whether a boolean `parameter` can be left unset, as one that isn't required and has no default can. Its input then
 * offers "not set" besides true and false; any other boolean is a checkbox.
 */
export function isUnsettableBoolean(parameter: HttpActionParameter): boolean {
  return parameter.required !== true && parameter.default === undefined;
}

/**
 * The value the form shows for `parameter`: the one the admin set, else its default, unless its input can't show it,
 * as a default of another type. A boolean that is a checkbox always has one, as the checkbox shows,
 * so a required one is never missing and its checkbox isn't marked required.
 */
export function getTestValue(
  parameter: HttpActionParameter,
  values: HttpActionTestValues,
): HttpParameterValue | undefined {
  const value = _.has(values, parameter.slug)
    ? values[parameter.slug]
    : parameter.default;
  return match(parameter)
    .with({ type: "boolean" }, () => {
      if (typeof value === "boolean") {
        return value;
      }
      return isUnsettableBoolean(parameter) ? undefined : false;
    })
    .with({ type: "enum" }, ({ values: enumValues }) =>
      typeof value === "string" && enumValues.includes(value)
        ? value
        : undefined,
    )
    .with({ type: P.union("integer", "number") }, ({ type }) =>
      typeof value === "string" || isValueOfType(value, type)
        ? value
        : undefined,
    )
    .otherwise(({ type }) => (isValueOfType(value, type) ? value : undefined));
}

function isNumberParameter(parameter: HttpActionParameter): boolean {
  return parameter.type === "integer" || parameter.type === "number";
}

/** Whether `value`, of a number `parameter`, is text that isn't a number, such as `-`, which a test can't send. */
export function isNotNumberText(
  parameter: HttpActionParameter,
  value: HttpParameterValue | undefined,
): boolean {
  return (
    isNumberParameter(parameter) &&
    typeof value === "string" &&
    Number.isNaN(Number(value))
  );
}

export function getTestRequestParameters(
  parameters: readonly HttpActionParameter[],
  values: HttpActionTestValues,
): HttpActionTestParameters {
  return Object.fromEntries(
    parameters.flatMap((parameter): [string, HttpParameterValue][] => {
      const value = getTestValue(parameter, values);
      if (value === undefined || value === "") {
        return [];
      }
      return [
        [parameter.slug, isNumberParameter(parameter) ? Number(value) : value],
      ];
    }),
  );
}

/** The body of the error a test was refused with: its message, error code and errors by parameter. */
export function getRefusedTestError(error: unknown) {
  const data = isObject(error) && isObject(error.data) ? error.data : {};
  return {
    message: getErrorMessage(error),
    ..._.pick(data, "error-code", "errors"),
  };
}

type FailedCondition = NonNullable<
  NonNullable<ActionTestResult["error"]>["failure-condition"]
>;

/**
 * The condition a test failed on, by its position and in words, `conditions` being those the test was sent with; by its
 * path alone when `conditions` has another condition at its index.
 */
export function getFailedConditionMessage(
  { index, path }: FailedCondition,
  conditions: readonly HttpActionFailureCondition[],
): string {
  const position = index + 1;
  const condition = conditions[index];
  const label =
    condition !== undefined && condition.path === path
      ? getFailureConditionLabel(condition)
      : path;
  return t`Failed: condition ${position}, ${label}`;
}

/**
 * The text the Test tab shows for a message body: JSON indented, and text as it is, with each `\n` escape as a line
 * break. Null for no body.
 */
export function getBodyText({
  body,
  content_type,
}: ActionTestBody): string | null {
  const text =
    content_type === "application/json"
      ? toIndentedJson(body)
      : typeof body === "string" && body !== ""
        ? body
        : null;
  // an n after an escaped backslash is no escape, as in "C:\\new"
  return text?.replace(/(?<!\\)((?:\\\\)*)\\n/g, "$1\n") ?? null;
}
