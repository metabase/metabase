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

export function getActionParametersError(
  action: ActionDefinition,
  parameters: ActionParameters,
): string | null {
  const unknownName = Object.keys(parameters).find(
    (name) => !_.has(action.parameters, name),
  );

  if (unknownName !== undefined) {
    return `"${unknownName}" is not a parameter of the action`;
  }

  const missingName = Object.keys(action.parameters).find((name) => {
    const value = parameters[name];

    return (
      action.parameters[name].required === true &&
      (value === undefined || value === null)
    );
  });

  if (missingName !== undefined) {
    return `"${missingName}" is required`;
  }

  const mistyped = Object.entries(action.parameters).find(
    ([name, { jsType }]) => {
      const value = parameters[name];
      const isEmptyValue = value === undefined || value === null;

      return !isEmptyValue && !isValueOfType(value, jsType);
    },
  );

  if (!mistyped) {
    return null;
  }

  const [name, { jsType }] = mistyped;

  return `"${name}" must be a ${jsType} value`;
}

export function isActionParameters<TAction extends ActionDefinition>(
  action: TAction,
  parameters: ActionParameters,
): parameters is ActionParametersFromDefinition<TAction> {
  return getActionParametersError(action, parameters) === null;
}
