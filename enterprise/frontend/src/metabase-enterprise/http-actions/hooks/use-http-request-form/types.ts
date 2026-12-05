import type {
  HttpActionBody,
  HttpActionDefinition,
  HttpActionParameter,
  HttpActionRequestTemplate,
  HttpActionResponse,
  HttpActionResultFieldType,
} from "metabase-types/api";

/** A query parameter, header or form field, which may have no name while it's being typed. */
export type Row = {
  name: string;
  value: string;
};

export type BodyType = HttpActionBody["type"];

/** The body, with the content of each type kept while another one is chosen, so switching back doesn't lose it. */
export type BodyValues = {
  type: BodyType;
  json: string;
  form: Row[];
  text: string;
};

export type ResultFieldType = HttpActionResultFieldType | "enum";

export type ResultRow = {
  name: string;
  /** Empty for the top-level field of the same name. */
  path: string;
  type: ResultFieldType;
  /** The values of an `enum`. */
  values: string[];
};

export type RequestValues = Omit<
  HttpActionRequestTemplate,
  "query" | "headers" | "body"
> & {
  query: Row[];
  headers: Row[];
  body: BodyValues;
};

export type ResponseValues = Omit<HttpActionResponse, "result"> & {
  result: ResultRow[];
};

/**
 * The values of the form of an `http_action`. A part that is edited as it's stored is at its stored path, which is the
 * key of the server's errors about it. The rows of a map and the body have shapes of their own.
 */
export type HttpRequestFormValues = {
  name: string;
  http_action: Omit<HttpActionDefinition, "request" | "response"> & {
    request: RequestValues;
    response: ResponseValues;
  };
};

export type ParameterItem = {
  parameter: HttpActionParameter;
  /** Whether a `{{params.x}}` placeholder uses the parameter. */
  isUsed: boolean;
};
