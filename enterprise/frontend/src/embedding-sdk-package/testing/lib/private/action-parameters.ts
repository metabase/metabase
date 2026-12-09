import type { ExecuteActionParams } from "embedding-sdk-bundle/lib/execute-action";
import type {
  ActionDefinition,
  ActionParametersFromDefinition,
  HttpActionDefinition,
  HttpActionParameters,
} from "embedding-sdk-package/hooks/public/use-action/types";
import type { SchemaJavaScriptType } from "embedding-sdk-shared/lib/create-metabase-query/schema";
import type { HttpActionParameter } from "metabase-types/api";

export type ActionParameters = NonNullable<ExecuteActionParams["parameters"]>;

export type MockedActionDefinition = ActionDefinition | HttpActionDefinition;

export type MockedActionParameters<TAction extends MockedActionDefinition> =
  TAction extends HttpActionDefinition
    ? HttpActionParameters<TAction>
    : ActionParametersFromDefinition<TAction>;

type HttpActionValueType = Exclude<HttpActionParameter["type"], "list">;

const JS_TYPES: Record<HttpActionValueType, SchemaJavaScriptType> = {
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

type ValueRule = { jsType?: SchemaJavaScriptType; values?: readonly string[] };

type ParameterRule = ValueRule & { required?: boolean; items?: ValueRule };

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

function getParametersError(
  rules: [slug: string, rule: ParameterRule][],
  parameters: ActionParameters,
  knownSlugs: string,
): string | null {
  const rulesBySlug = new Map(rules);
  const unknownSlug = Object.keys(parameters).find(
    (slug) => !rulesBySlug.has(slug),
  );

  if (unknownSlug !== undefined) {
    return `"${unknownSlug}" is not ${knownSlugs}`;
  }

  const isEmpty = (slug: string) =>
    parameters[slug] === undefined || parameters[slug] === null;

  const missingSlug = rules.find(
    ([slug, { required }]) => required === true && isEmpty(slug),
  )?.[0];

  if (missingSlug !== undefined) {
    return `"${missingSlug}" is required`;
  }

  for (const [slug, rule] of rules) {
    const error = isEmpty(slug)
      ? null
      : getParameterValueError(rule, parameters[slug]);
    if (error !== null) {
      return `"${slug}" ${error}`;
    }
  }
  return null;
}

function toValueRule(value: {
  type: HttpActionValueType;
  values?: readonly string[];
}): ValueRule {
  return { jsType: JS_TYPES[value.type], values: value.values };
}

function getHttpActionParameterRule(
  parameter: NonNullable<
    HttpActionDefinition["http_action"]["parameters"]
  >[number],
): [slug: string, rule: ParameterRule] {
  return [
    parameter.slug,
    parameter.type === "list"
      ? { required: parameter.required, items: toValueRule(parameter.items) }
      : { required: parameter.required, ...toValueRule(parameter) },
  ];
}

export function getActionParametersError(
  action: MockedActionDefinition,
  parameters: ActionParameters,
): string | null {
  return "http_action" in action
    ? getParametersError(
        (action.http_action.parameters ?? [])
          .filter((parameter) => parameter.hidden !== true)
          .map(getHttpActionParameterRule),
        parameters,
        "a parameter of the action",
      )
    : getParametersError(
        Object.values(action.table.fields ?? {}).map((field) => [
          field.slug,
          field,
        ]),
        parameters,
        "a column of the action's table",
      );
}

export function isActionParameters<TAction extends MockedActionDefinition>(
  action: TAction,
  parameters: ActionParameters,
): parameters is MockedActionParameters<TAction> {
  return getActionParametersError(action, parameters) === null;
}
