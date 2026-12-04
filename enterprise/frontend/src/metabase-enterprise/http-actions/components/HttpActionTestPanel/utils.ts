import { match } from "ts-pattern";
import { t } from "ttag";
import _ from "underscore";

import { getErrorMessage } from "metabase/api/utils";
import type {
  ActionProviderTemplate,
  ActionTestResult,
  HttpActionDraft,
  HttpActionFailureCondition,
  HttpActionProviderDefinition,
  HttpActionTestParameters,
  WritebackActionId,
} from "metabase-types/api";
import { isObject } from "metabase-types/guards";

import { getFailureConditionLabel, getListValueError } from "../../utils";

import type {
  HttpActionTestParameter,
  HttpActionTestTarget,
  HttpActionTestValue,
  HttpActionTestValues,
} from "./types";

/**
 * Whether `parameter` is a boolean that can be left unset, as one that isn't required and has no default can. Its
 * input then offers "not set" besides true and false; any other boolean is a checkbox.
 */
export function isUnsettableBoolean(
  parameter: HttpActionTestParameter,
): boolean {
  return (
    parameter.type === "boolean" &&
    parameter.required !== true &&
    parameter.default === undefined
  );
}

/**
 * The value the form shows for `parameter`: the one the admin set, else its default, unless its input can't show it,
 * as when the parameter's type has changed since. A boolean that is a checkbox always has one, as the checkbox shows,
 * so a required one is never missing and its checkbox isn't marked required.
 */
export function getTestValue(
  parameter: HttpActionTestParameter,
  values: HttpActionTestValues,
): HttpActionTestValue | undefined {
  const value = _.has(values, parameter.slug)
    ? values[parameter.slug]
    : parameter.default;
  return match(parameter.type)
    .with("integer", "number", () =>
      typeof value === "number" ? value : undefined,
    )
    .with("boolean", () => {
      if (typeof value === "boolean") {
        return value;
      }
      return isUnsettableBoolean(parameter) ? undefined : false;
    })
    .with("enum", () =>
      typeof value === "string" && parameter.values?.includes(value)
        ? value
        : undefined,
    )
    .with("string", "date", "datetime", () =>
      typeof value === "string" ? value : undefined,
    )
    .with("list", () => (Array.isArray(value) ? value : undefined))
    .exhaustive();
}

/** Why `value` of `parameter` can't be sent: a number field's text, or a number item's, that isn't a number. */
export function getTestValueError(
  parameter: HttpActionTestParameter,
  value: HttpActionTestValue | undefined,
): string | undefined {
  if (parameter.type === "list") {
    return Array.isArray(value)
      ? getListValueError(parameter.items.type, value)
      : undefined;
  }
  return Number.isNaN(value) ? t`Enter a number.` : undefined;
}

export function getTestRequestParameters(
  parameters: readonly HttpActionTestParameter[],
  values: HttpActionTestValues,
): HttpActionTestParameters {
  return Object.fromEntries(
    parameters.flatMap((parameter): [string, HttpActionTestValue][] => {
      const value = getTestValue(parameter, values);
      return value === undefined || value === ""
        ? []
        : [[parameter.slug, value]];
    }),
  );
}

/**
 * The typed parameters of `template`, as the template action with `definition` narrows them. A list's items narrowed
 * keep the template's item type, as an override's items have none.
 */
export function getProviderActionTestParameters(
  template: ActionProviderTemplate | undefined,
  definition: HttpActionProviderDefinition,
): HttpActionTestParameter[] {
  return (template?.parameters ?? []).map(
    (parameter): HttpActionTestParameter => {
      const override = definition.parameters?.[parameter.slug];
      return parameter.type === "list"
        ? {
            ...parameter,
            ...override,
            items: { ...parameter.items, ...override?.items },
          }
        : { ...parameter, ...override };
    },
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

/**
 * The test of `draft`: once its action is saved, as `actionId`, a draft of that action, so that the run names the
 * action in its audit row and in `{{action.entity_id}}`.
 */
export function getDraftTestTarget(
  draft: HttpActionDraft,
  actionId: WritebackActionId | undefined,
): HttpActionTestTarget {
  return actionId === undefined
    ? { action: draft }
    : { action_id: actionId, action: draft };
}

/**
 * Whether `current` asks the upstream for something else than `sent` did, so that a response to `sent` may no longer
 * be what it would answer. How the response is read doesn't count, as it doesn't change the answer. An action that
 * can't be tested has changed.
 */
export function isTestRequestChanged(
  sent: HttpActionTestTarget,
  current: HttpActionTestTarget | undefined,
): boolean {
  return (
    current === undefined ||
    !_.isEqual(getRequestPart(sent), getRequestPart(current))
  );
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

export const getStaleTestResponseMessage = () =>
  t`This response is from before your latest changes.`;

function getRequestPart(target: HttpActionTestTarget) {
  return "action" in target && target.action.type === "http_action"
    ? _.omit(target.action.http_action, "response")
    : target;
}
