import type { ExecuteActionParams } from "embedding-sdk-bundle/lib/execute-action";
import type {
  ActionDefinition,
  ActionParametersFromDefinition,
  HttpActionDefinition,
  HttpActionParameters,
} from "embedding-sdk-package/hooks/public/use-action/types";
import type { SchemaJavaScriptType } from "embedding-sdk-shared/lib/create-metabase-query/schema";

export type ActionParameters = NonNullable<ExecuteActionParams["parameters"]>;

export type MockedActionDefinition = ActionDefinition | HttpActionDefinition;

export type MockedActionParameters<TAction extends MockedActionDefinition> =
  TAction extends HttpActionDefinition
    ? HttpActionParameters<TAction["parameters"]>
    : ActionParametersFromDefinition<TAction>;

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

type ParameterRule = { jsType?: SchemaJavaScriptType; required?: boolean };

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

  const mistyped = rules.find(
    ([slug, { jsType }]) =>
      !isEmpty(slug) && !isValueOfType(parameters[slug], jsType),
  );

  return mistyped
    ? `"${mistyped[0]}" must be a ${mistyped[1].jsType} value`
    : null;
}

export function getActionParametersError(
  action: MockedActionDefinition,
  parameters: ActionParameters,
): string | null {
  return "type" in action
    ? getParametersError(
        Object.entries(action.parameters),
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
