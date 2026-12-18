import _ from "underscore";

import type { ExecuteActionParams } from "embedding-sdk-bundle/lib/execute-action";
import type {
  ActionDefinition,
  ActionParameterDefinition,
  ActionParametersFromDefinition,
  DefinedHttpAction,
  HttpActionParameters,
  HttpParameterType,
} from "embedding-sdk-package/hooks/public/use-action/types";
import type { SchemaJavaScriptType } from "embedding-sdk-shared/lib/create-metabase-query/schema";

export type ActionParameters = NonNullable<ExecuteActionParams["parameters"]>;

export type MockedActionDefinition = ActionDefinition | DefinedHttpAction;

export type MockedActionParameters<TAction extends MockedActionDefinition> =
  TAction extends DefinedHttpAction
    ? HttpActionParameters<TAction>
    : ActionParametersFromDefinition<TAction>;

type ValueRule = Pick<ActionParameterDefinition, "jsType"> & {
  values?: readonly string[];
};

type ParameterRule = ValueRule & { required?: boolean; items?: ValueRule };

const JS_TYPES: Record<HttpParameterType, SchemaJavaScriptType> = {
  string: "string",
  date: "string",
  datetime: "string",
  enum: "string",
  integer: "number",
  number: "number",
  boolean: "boolean",
};

function isValueOfType(
  value: unknown,
  jsType: SchemaJavaScriptType | undefined,
): boolean {
  if (jsType === undefined || jsType === "unknown") {
    return true;
  }

  if (jsType === "Date") {
    return typeof value === "string" || value instanceof Date;
  }

  return typeof value === jsType;
}

const isHttpAction = (
  action: MockedActionDefinition,
): action is DefinedHttpAction =>
  "type" in action && action.type === "http_action";

function toValueRule(value: {
  type: HttpParameterType;
  values?: readonly string[];
}): ValueRule {
  return { jsType: JS_TYPES[value.type], values: value.values };
}

function getParameterRules(
  action: MockedActionDefinition,
): Record<string, ParameterRule> {
  if (isHttpAction(action)) {
    return Object.fromEntries(
      Object.entries(action.parameters).map(([slug, parameter]) => [
        slug,
        parameter.type === "list"
          ? {
              required: parameter.required,
              items: toValueRule(parameter.items),
            }
          : { required: parameter.required, ...toValueRule(parameter) },
      ]),
    );
  }

  if ("parameters" in action) {
    return action.parameters;
  }

  // The action of an app built for Metabase 65 or 66 takes its table's fields,
  // by `slug`, and the database decides which of them a row needs.
  return Object.fromEntries(
    Object.values(action.table.fields ?? {}).map(({ slug, jsType }) => [
      slug,
      { jsType },
    ]),
  );
}

function getValueError(
  { jsType, values }: ValueRule,
  value: unknown,
  describeType: (jsType: string | undefined) => string,
): string | null {
  if (!isValueOfType(value, jsType)) {
    return describeType(jsType);
  }

  return values === undefined ||
    (typeof value === "string" && values.includes(value))
    ? null
    : `must be one of ${values.join(", ")}`;
}

function getParameterValueError(
  { items, ...rule }: ParameterRule,
  value: unknown,
): string | null {
  if (items === undefined) {
    return getValueError(rule, value, (jsType) => `must be a ${jsType} value`);
  }

  const listError = (jsType: string | undefined) =>
    `must be a list of ${jsType} values`;

  return Array.isArray(value)
    ? (value
        .map((item) => getValueError(items, item, listError))
        .find((error) => error !== null) ?? null)
    : listError(items.jsType);
}

export function getActionParametersError(
  action: MockedActionDefinition,
  parameters: ActionParameters,
): string | null {
  const rules = getParameterRules(action);
  // The server ignores a null; only the deprecated table-defined action of an
  // app built for Metabase 65 or 66 is typed to send one, and an HTTP action
  // takes it as a parameter left out.
  const acceptsNull = isHttpAction(action) || !("parameters" in action);
  const unknownName = Object.keys(parameters).find(
    (name) => !_.has(rules, name),
  );

  if (unknownName !== undefined) {
    return `"${unknownName}" is not a parameter of the action`;
  }

  for (const [name, rule] of Object.entries(rules)) {
    const value = parameters[name];

    if (value === undefined || value === null) {
      if (rule.required === true) {
        return `"${name}" is required`;
      }
      if (value === null && !acceptsNull) {
        return `"${name}" can't be null: an action can't clear a column, so leave it out`;
      }
    } else {
      const error = getParameterValueError(rule, value);
      if (error !== null) {
        return `"${name}" ${error}`;
      }
    }
  }

  return null;
}

export function isActionParameters<TAction extends MockedActionDefinition>(
  action: TAction,
  parameters: ActionParameters,
): parameters is MockedActionParameters<TAction> {
  return getActionParametersError(action, parameters) === null;
}
