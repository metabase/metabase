import type { ExecuteActionParams } from "embedding-sdk-bundle/lib/execute-action";
import type {
  ActionDefinition,
  ActionParametersFromDefinition,
  HttpActionDefinition,
  HttpActionParameterSchema,
  HttpActionParameters,
  HttpActionValueSchema,
} from "embedding-sdk-package/hooks/public/use-action/types";
import type {
  SchemaJavaScriptType,
  TableFieldSchema,
} from "embedding-sdk-shared/lib/create-metabase-query/schema";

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

function getTableActionParametersError(
  action: ActionDefinition,
  parameters: ActionParameters,
): string | null {
  const fieldsBySlug = new Map<string, TableFieldSchema>(
    Object.values(action.table.fields ?? {}).map((field) => [
      field.slug,
      field,
    ]),
  );

  const unknownSlug = Object.keys(parameters).find(
    (slug) => !fieldsBySlug.has(slug),
  );

  if (unknownSlug !== undefined) {
    return `"${unknownSlug}" is not a column of the action's table`;
  }

  const mistypedField = [...fieldsBySlug.values()].find((field) => {
    const value = parameters[field.slug];
    const isEmptyValue = value === undefined || value === null;

    return !isEmptyValue && !isValueOfType(value, field.jsType);
  });

  return mistypedField
    ? `"${mistypedField.slug}" must be a ${mistypedField.jsType} value`
    : null;
}

function isValueOfSchema(value: unknown, schema: HttpActionValueSchema) {
  return (
    isValueOfType(value, schema.jsType) &&
    (schema.values === undefined ||
      (typeof value === "string" && schema.values.includes(value)))
  );
}

function getValueError(
  schema: HttpActionValueSchema,
  value: unknown,
  describeType: (jsType: string) => string,
): string | null {
  if (isValueOfSchema(value, schema)) {
    return null;
  }

  return isValueOfType(value, schema.jsType) && schema.values
    ? `must be one of ${schema.values.join(", ")}`
    : describeType(schema.jsType);
}

function getParameterValueError(
  schema: HttpActionParameterSchema,
  value: unknown,
): string | null {
  if (!("items" in schema)) {
    return getValueError(
      schema,
      value,
      (jsType) => `must be a ${jsType} value`,
    );
  }

  const listError = (jsType: string) => `must be a list of ${jsType} values`;

  return Array.isArray(value)
    ? (value
        .map((item) => getValueError(schema.items, item, listError))
        .find((error) => error !== null) ?? null)
    : listError(schema.items.jsType);
}

function getHttpActionParametersError(
  action: HttpActionDefinition,
  parameters: ActionParameters,
): string | null {
  const unknownSlug = Object.keys(parameters).find(
    (slug) => !Object.hasOwn(action.parameters, slug),
  );

  if (unknownSlug !== undefined) {
    return `"${unknownSlug}" is not a parameter of the action`;
  }

  const schemas = Object.entries(action.parameters);
  const isEmpty = (slug: string) =>
    parameters[slug] === undefined || parameters[slug] === null;

  const missingSlug = schemas.find(
    ([slug, { required }]) => required === true && isEmpty(slug),
  )?.[0];

  if (missingSlug !== undefined) {
    return `"${missingSlug}" is required`;
  }

  const errors = schemas.flatMap(([slug, schema]) => {
    const error = isEmpty(slug)
      ? null
      : getParameterValueError(schema, parameters[slug]);

    return error === null ? [] : [`"${slug}" ${error}`];
  });

  return errors[0] ?? null;
}

export function getActionParametersError(
  action: MockedActionDefinition,
  parameters: ActionParameters,
): string | null {
  return "type" in action
    ? getHttpActionParametersError(action, parameters)
    : getTableActionParametersError(action, parameters);
}

export function isActionParameters<TAction extends MockedActionDefinition>(
  action: TAction,
  parameters: ActionParameters,
): parameters is MockedActionParameters<TAction> {
  return getActionParametersError(action, parameters) === null;
}
