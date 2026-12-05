import type {
  HttpActionBody,
  HttpActionParameter,
  HttpActionResultFieldType,
  HttpRequestMethod,
} from "metabase-types/api";

/** A row of query parameters, headers or form fields, which may have no name while it's being typed. */
export type HttpActionEntry = {
  name: string;
  value: string;
};

export type HttpActionBodyType = HttpActionBody["type"];

export type HttpRequestDraft = {
  method: HttpRequestMethod;
  url: string;
  query: HttpActionEntry[];
  headers: HttpActionEntry[];
  bodyType: HttpActionBodyType;
  /** The content of each body type is kept while another one is chosen, so switching back doesn't lose it. */
  jsonBody: string;
  formBody: HttpActionEntry[];
  textBody: string;
  graphqlQuery: string;
  /** The JSON text of the GraphQL variables, empty for none. */
  graphqlVariables: string;
  timeoutMs: number | undefined;
  /** Undefined when the action doesn't say, which means it doesn't send it. */
  signIdentity: boolean | undefined;
};

export type HttpResultFieldDraftType = HttpActionResultFieldType | "enum";

export type HttpResultFieldDraft = {
  name: string;
  /** Empty for the top-level field of the same name. */
  path: string;
  type: HttpResultFieldDraftType;
  /** The values of an `enum`. */
  values: string[];
};

/** What a `failure_when` condition matches at its path: a value that isn't empty, one that equals its value, or none. */
export type HttpFailureConditionKind = "has-value" | "equals" | "absent";

export type HttpFailureConditionDraft = {
  path: string;
  kind: HttpFailureConditionKind;
  /** The JSON text of the value an `equals` compares with. */
  value: string;
};

export type HttpResponseDraft = {
  /** Empty for any 2xx. */
  successStatus: number[];
  errorMessage: string;
  /** Undefined while the action has no conditions of its own, so a GraphQL body's default applies. */
  failureWhen: HttpFailureConditionDraft[] | undefined;
  result: HttpResultFieldDraft[];
  /** How long a successful result is reused, in seconds; undefined keeps none. */
  cacheTtlSeconds: number | undefined;
};

/** An `http_action` as its editor changes it, with its name. */
export type HttpActionEditorDraft = {
  name: string;
  request: HttpRequestDraft;
  /**
   * The parameters the action has kept or the admin has changed. A `{{params.x}}` placeholder that names none of them
   * adds one when the action is saved.
   */
  parameters: HttpActionParameter[];
  secrets: string[];
  env: string[];
  response: HttpResponseDraft;
};

/**
 * Messages by the key of the part of the action they are about, as a 400 from a save keys them:
 * `http_action.request.url`.
 */
export type HttpActionErrors = Partial<Record<string, string>>;

/** The errors a save of `draft` was refused with. */
export type SubmittedErrors<Draft> = {
  draft: Draft;
  errors: HttpActionErrors;
};

export type HttpActionParameterItem = {
  parameter: HttpActionParameter;
  /** Whether a `{{params.x}}` placeholder uses the parameter. */
  isUsed: boolean;
};
