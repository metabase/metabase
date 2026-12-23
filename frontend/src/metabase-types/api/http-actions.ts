import type {
  ActionExecutionResult,
  ExecuteActionRequest,
  WritebackAction,
  WritebackActionId,
  WritebackParameter,
} from "./actions";
import type { CollectionId } from "./collection";
import type { BaseEntityId } from "./entity-id";
import type { UserId, UserInfo } from "./user";
import type { JSONValue } from "./util";

export type HttpActionType = HttpAction["type"];

export type HttpRequestMethod = "GET" | "POST" | "PUT" | "PATCH" | "DELETE";

export type HttpActionBody =
  | { type: "json"; content: unknown }
  | { type: "form"; content: Record<string, string> }
  | { type: "text"; content: string }
  /** `query` is sent as written; `variables` is filled in as a `json` body's content is. */
  | { type: "graphql"; query: string; variables?: Record<string, unknown> }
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

/** What each item of a list parameter is: its type and that type's limits. */
export type HttpActionListItems = ByType<{
  [K in Exclude<keyof HttpScalarParameterFields, "boolean">]: Omit<
    HttpScalarParameterFields[K],
    "default"
  >;
}>;

export type HttpActionParameter =
  | HttpActionScalarParameter
  | (HttpActionParameterBase & {
      type: "list";
      items: HttpActionListItems;
      min_items?: number;
      /** At most 100 items without it. */
      max_items?: number;
      default?: HttpParameterListValue;
    });

export type HttpActionListItemType = HttpActionListItems["type"];

/** The value of a list parameter. A test's input keeps text that a number item couldn't convert as it was typed. */
export type HttpParameterListValue = (string | number)[];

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

/**
 * What makes a response with a success status a failure: the value at `path` isn't empty (missing, null, `false`, `""`,
 * `[]` or `{}`), equals `equals` as JSON, or, with `absent`, is missing or null. It has `equals` or `absent`, not both.
 */
export type HttpActionFailureCondition = {
  path: string;
  equals?: JSONValue;
  absent?: true;
};

/** How long the `result` of a success may be reused, from 1 to 3600 seconds. */
export type HttpActionCache = {
  ttl_seconds: number;
};

export type HttpActionResponse = {
  success_status?: number[];
  error_message?: string;
  /** With a `graphql` body, `[{path: "errors"}]` when absent; a list of the action's own, empty included, replaces it. */
  failure_when?: HttpActionFailureCondition[];
  result?: Record<string, HttpActionResultField>;
  cache?: HttpActionCache;
};

/**
 * How an HTTP action reads the response: each key replaces its service's, but `cache`, which only narrows the
 * service's: `false` keeps no result, and a TTL lowers the service's.
 */
export type HttpActionOwnResponse = Omit<HttpActionResponse, "cache"> & {
  cache?: false | HttpActionCache;
};

export type HttpActionDefinition = {
  /** The entity id of the service it calls. */
  service: BaseEntityId;
  parameters?: HttpActionParameter[];
  request: HttpActionRequest;
  response?: HttpActionOwnResponse;
};

export type HttpActionStatusValue = "ok" | "needs-setup" | "broken";

export type HttpActionStatus = {
  status: HttpActionStatusValue;
  reasons: string[];
};

/** The names the placeholders of an action's request, merged with its service's, use, each once, sorted. */
type HttpActionTemplateNames = {
  params: string[];
  secrets: string[];
  variables: string[];
};

export type HttpAction = {
  id: WritebackActionId;
  type: "http_action";
  name: string;
  description: string | null;
  http_action: HttpActionDefinition;
  /** Computed by the server from the definition. */
  parameters?: WritebackParameter[];
  status?: HttpActionStatus;
  /** Null when the definition doesn't resolve, as when its service is missing. */
  template_names?: HttpActionTemplateNames | null;
  archived: boolean;
  collection_id: CollectionId | null;
  creator_id: UserId;
  creator?: UserInfo;
  created_at: string;
  updated_at: string;
  entity_id: BaseEntityId;
  can_write?: boolean;
  /** When an admin last cleared its result cache: a result stored before it isn't served again. */
  cache_invalidated_at?: string | null;
};

/** Any action `GET /api/action/:id` serves a superuser. */
export type DataStudioAction = WritebackAction | HttpAction;

/**
 * An HTTP action in `GET /api/action`'s list, which leaves out its definition when the instance lacks the Data apps
 * feature.
 */
export type HttpActionListItem = Omit<HttpAction, "http_action"> & {
  http_action?: HttpActionDefinition;
};

/** An action of the Data actions tree's list. */
export type DataActionListItem = WritebackAction | HttpActionListItem;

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

/**
 * How a data app's dev preview runs an HTTP action: an admin runs the action `loadAction` reads from its file, and
 * anyone else runs nothing.
 */
export type HttpActionPreview =
  | { type: "run"; loadAction: () => Promise<HttpActionFileAction> }
  | { type: "skip" };

/** A read of an HTTP action that caches. Its key is the action and the parameters. */
export type QueryHttpActionRequest = Omit<
  ExecuteActionRequest,
  "requestId" | "parameters"
> & {
  parameters: HttpActionTestParameters;
  /** Skips the server's stored result and stores a new one, for a superuser only. */
  fresh?: boolean;
  /** In a data app's dev preview, the saved action doesn't run. */
  preview?: HttpActionPreview;
};

/** A reader's list of reads of an HTTP action, page after page. Its key is the reader, the action and the first page's parameters. */
export type QueryHttpActionPagesRequest = QueryHttpActionRequest & {
  /** Keeps each reader's list apart, as two lists of the same first page may read on differently. */
  listId: string;
  /** The next page's parameters, or `null` (or `undefined`) for none. */
  getNextParams: (
    lastPage: ActionExecutionResult,
    pages: ActionExecutionResult[],
    pageParams: Record<string, unknown>[],
  ) => HttpActionTestParameters | null | undefined;
  /** Skips the results the frontend keeps, but not the server's. */
  refetch?: boolean;
};

export type HttpActionRead = {
  result: ActionExecutionResult;
  /** When the request that got `result` was sent to the upstream, in ms on the browser's clock. */
  fetchedAt: number;
  /** How long after `fetchedAt` the frontend serves the result again: 0 when the server didn't say. */
  ttlSeconds: number;
};

export type HttpActionTestParameters = Record<
  string,
  string | number | boolean | null | HttpParameterListValue
>;

export type TestHttpActionRequest = {
  action_id: WritebackActionId;
  parameters?: HttpActionTestParameters;
};

/**
 * A message body of a test run: a JSON value when `content_type` is `application/json`, and otherwise its text, with
 * its media type, or null for none.
 */
export type ActionTestBody = {
  body: unknown;
  content_type: string | null;
};

export type ActionTestResult = {
  request: ActionTestBody & {
    method: string;
    url: string;
    headers: Record<string, string>;
  };
  response?: ActionTestBody & {
    status: number;
    headers: Record<string, unknown>;
    truncated: boolean;
  };
  result?: Record<string, unknown>;
  error?: {
    message: string;
    "error-code": string;
    /** The `failure_when` condition a success status matched, by its index in the list. */
    "failure-condition"?: { index: number; path: string };
  };
};

/** An HTTP action as a list of the actions that use something names it. */
export type HttpActionReference = { id: WritebackActionId; name: string };

/** A stored secret or variable of a service, with the unarchived actions that use its name. */
type StoredHttpRequestItem<TStoredFields> = TStoredFields & {
  id: number;
  service_entity_id: string;
  name: string;
  set: true;
  actions: HttpActionReference[];
  creator?: Pick<UserInfo, "id" | "common_name"> | null;
  creator_id?: UserId | null;
  created_at: string;
  updated_at: string;
};

/** A name that the service or its actions use and that no stored item has. */
type UnstoredHttpRequestItem = { name: string; set: false };

export type HttpRequestSecretId = number;

export type StoredHttpRequestSecret = StoredHttpRequestItem<{
  allowed_hosts: string[];
}>;

export type HttpRequestSecret =
  | StoredHttpRequestSecret
  | UnstoredHttpRequestItem;

export type CreateHttpRequestSecretRequest = {
  serviceId: HttpServiceId;
  name: string;
  value: string;
  allowed_hosts: string[];
};

/** A PUT that changes `allowed_hosts` must include `value`. */
export type UpdateHttpRequestSecretRequest = {
  serviceId: HttpServiceId;
  id: HttpRequestSecretId;
} & Partial<Omit<CreateHttpRequestSecretRequest, "serviceId">>;

export type HttpRequestVariableId = number;

export type StoredHttpRequestVariable = StoredHttpRequestItem<{
  value: string | null;
}>;

export type HttpRequestVariable =
  | StoredHttpRequestVariable
  | UnstoredHttpRequestItem;

export type CreateHttpRequestVariableRequest = {
  serviceId: HttpServiceId;
  name: string;
  value: string;
};

export type UpdateHttpRequestVariableRequest = {
  serviceId: HttpServiceId;
  id: HttpRequestVariableId;
  name?: string;
  value?: string;
};

/** A stored secret or variable of a service, by the service's id and its own. */
export type HttpRequestItemKey = {
  serviceId: HttpServiceId;
  id: number;
};

export type HttpServiceId = number;

/** The details of a secret of a service: a description, and the origins the form that sets it starts with. */
export type HttpServiceSecretDetail = {
  name: string;
  description?: string | null;
  allowed_hosts?: string[];
};

/** The details of a variable of a service: a description, and the default its actions use while it isn't set. */
export type HttpServiceVariableDetail = {
  name: string;
  description?: string | null;
  default?: string;
};

/** The part of the request every action of a service sends. */
export type HttpServiceRequest = HttpActionRunSettings & {
  url: string;
  headers?: Record<string, string>;
};

export type HttpServiceDefinition = {
  secrets?: HttpServiceSecretDetail[] | null;
  variables?: HttpServiceVariableDetail[] | null;
  request: HttpServiceRequest;
  response?: HttpActionResponse | null;
};

/**
 * `needs-setup` while a secret or variable that the service or its actions use has no value and no default, or while
 * this instance can't sign the user's identity that the service sends.
 */
export type HttpServiceStatus = "ok" | "needs-setup";

/** A service, which only an import writes, or Metabase for a built-in; the instance sets its secrets and variables. */
export type HttpService = HttpServiceDefinition & {
  id: HttpServiceId;
  entity_id: string;
  name: string;
  description?: string | null;
  /** The key of a built-in service, which Metabase ships; null for a custom one. */
  builtin?: string | null;
  created_at: string;
  updated_at: string;
  /** How many unarchived actions name it. */
  action_count: number;
  status: HttpServiceStatus;
  /** Why it needs setup, in order; empty when it's `ok`. */
  status_reasons: string[];
};
