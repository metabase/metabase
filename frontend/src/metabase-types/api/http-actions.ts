type HttpActionParameterBase = {
  slug: string;
  name?: string;
  description?: string | null;
  required?: boolean;
  hidden?: boolean;
};

/** Each scalar parameter type's own fields: its default and its limits. */
type HttpScalarParameterFields = {
  string: { default?: string; max_length?: number };
  integer: { default?: number; min?: number; max?: number };
  number: { default?: number; min?: number; max?: number };
  boolean: { default?: boolean };
  date: { default?: string };
  datetime: { default?: string };
  enum: { default?: string; values: string[] };
};

/** One member per key of `TFields`, with that key as its `type`. */
type ByType<TFields> = {
  [K in keyof TFields]: { type: K } & TFields[K];
}[keyof TFields];

type HttpActionScalarParameter = HttpActionParameterBase &
  ByType<HttpScalarParameterFields>;

export type HttpActionParameter = HttpActionScalarParameter;

export type HttpActionResultFieldType =
  | "string"
  | "integer"
  | "number"
  | "boolean"
  | "json";

/**
 * An HTTP action as its YAML file holds it, but its collection: what a data app's dev preview runs. The server checks
 * its definition.
 */
export type HttpActionFileAction = {
  entity_id?: string;
  name: string;
  description?: string | null;
  type: "http_action";
  http_action: Record<string, unknown>;
};

/** A run of an HTTP action without saving it, which a data app's dev preview sends for an admin. */
export type RunHttpActionDefinitionRequest = {
  action: HttpActionFileAction;
  parameters: HttpActionTestParameters;
};

/** How a data app's dev preview reads an HTTP action: an admin runs it from its file, and anyone else runs nothing. */
export type HttpActionPreview = { type: "run" } | { type: "skip" };

export type HttpActionTestParameters = Record<
  string,
  string | number | boolean | null
>;
