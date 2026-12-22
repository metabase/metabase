import _ from "underscore";

import type { ExecuteActionParams } from "embedding-sdk-bundle/lib/execute-action";
import type {
  ActionDefinition,
  ActionParameterDefinition,
  ActionParametersFromDefinition,
} from "embedding-sdk-package/hooks/public/use-action/types";

export type ActionParameters = NonNullable<ExecuteActionParams["parameters"]>;

function isValueOfType(
  value: unknown,
  jsType: ActionParameterDefinition["jsType"],
): boolean {
  if (jsType === undefined || jsType === "unknown") {
    return true;
  }

  if (jsType === "Date") {
    return typeof value === "string" || value instanceof Date;
  }

  return typeof value === jsType;
}

function getParameterDefinitions(
  action: ActionDefinition,
): Record<string, ActionParameterDefinition> {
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

export function getActionParametersError(
  action: ActionDefinition,
  parameters: ActionParameters,
): string | null {
  const definitions = getParameterDefinitions(action);
  // The server ignores a null; only the deprecated table-defined action of an
  // app built for Metabase 65 or 66 is typed to send one.
  const acceptsNull = !("parameters" in action);
  const unknownName = Object.keys(parameters).find(
    (name) => !_.has(definitions, name),
  );

  if (unknownName !== undefined) {
    return `"${unknownName}" is not a parameter of the action`;
  }

  for (const [name, { jsType, required }] of Object.entries(definitions)) {
    const value = parameters[name];

    if (value === undefined || value === null) {
      if (required === true) {
        return `"${name}" is required`;
      }
      if (value === null && !acceptsNull) {
        return `"${name}" can't be null: an action can't clear a column, so leave it out`;
      }
    } else if (!isValueOfType(value, jsType)) {
      return `"${name}" must be a ${jsType} value`;
    }
  }

  return null;
}

export function isActionParameters<TAction extends ActionDefinition>(
  action: TAction,
  parameters: ActionParameters,
): parameters is ActionParametersFromDefinition<TAction> {
  return getActionParametersError(action, parameters) === null;
}
