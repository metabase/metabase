import type { BaseEntityId } from "./entity-id";

export type HttpRequestMethod = "GET" | "POST" | "PUT" | "PATCH" | "DELETE";

export type HttpActionBody =
  | { type: "json"; content: unknown }
  | { type: "form"; content: Record<string, string> }
  | { type: "text"; content: string }
  | { type: "none" };

type HttpActionRunSettings = {
  timeout_ms?: number;
  sign_identity?: boolean;
};

/**
 * The part of the request an HTTP action adds to its service's: the path after the service's URL, and the rest. Whether
 * the user's identity is sent is the service's alone.
 */
export type HttpActionRequest = Pick<HttpActionRunSettings, "timeout_ms"> & {
  method: HttpRequestMethod;
  path?: string;
  headers?: Record<string, string>;
  query?: Record<string, string>;
  body?: HttpActionBody;
};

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

export type HttpActionResultField =
  | HttpActionResultFieldType
  | { type: HttpActionResultFieldType; path?: string }
  | { type: "enum"; path?: string; values: string[] };

export type HttpActionResponse = {
  success_status?: number[];
  error_message?: string;
  result?: Record<string, HttpActionResultField>;
};

export type HttpActionDefinition = {
  /** The entity id of the service it calls. */
  service: BaseEntityId;
  parameters?: HttpActionParameter[];
  request: HttpActionRequest;
  /** Each key replaces the service's. */
  response?: HttpActionResponse;
};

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
