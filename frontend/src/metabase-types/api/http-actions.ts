import type {
  ActionExecutionResult,
  ParametersForActionExecution,
  WritebackActionId,
  WritebackParameter,
} from "./actions";
import type { CollectionId } from "./collection";
import type { BaseEntityId } from "./entity-id";
import type { UserId, UserInfo } from "./user";

export type HttpActionType = "http_action" | "http_action_provider";

export type HttpRequestMethod = "GET" | "POST" | "PUT" | "PATCH" | "DELETE";

export type HttpActionBody =
  | { type: "json"; content: unknown }
  | { type: "form"; content: Record<string, string> }
  | { type: "text"; content: string }
  /** `query` is sent as written; `variables` is filled in as a `json` body's content is. */
  | { type: "graphql"; query: string; variables?: Record<string, unknown> }
  | { type: "none" };

export type HttpActionRequestTemplate = {
  method: HttpRequestMethod;
  url: string;
  headers?: Record<string, string>;
  query?: Record<string, string>;
  body?: HttpActionBody;
  timeout_ms?: number;
  sign_identity?: boolean;
};

type HttpActionParameterBase = {
  slug: string;
  name?: string;
  description?: string | null;
  required?: boolean;
  hidden?: boolean;
};

export type HttpActionParameter =
  | (HttpActionParameterBase & {
      type: "string";
      default?: string;
      max_length?: number;
    })
  | (HttpActionParameterBase & {
      type: "integer";
      default?: number;
      min?: number;
      max?: number;
    })
  | (HttpActionParameterBase & {
      type: "number";
      default?: number;
      min?: number;
      max?: number;
    })
  | (HttpActionParameterBase & { type: "boolean"; default?: boolean })
  | (HttpActionParameterBase & { type: "date"; default?: string })
  | (HttpActionParameterBase & { type: "datetime"; default?: string })
  | (HttpActionParameterBase & {
      type: "enum";
      values: string[];
      default?: string;
    })
  | (HttpActionParameterBase & {
      type: "list";
      items: HttpActionListItems;
      min_items?: number;
      /** At most 100 items without it. */
      max_items?: number;
      default?: HttpParameterListValue;
    });

export type HttpActionScalarParameter = Exclude<
  HttpActionParameter,
  { type: "list" }
>;

/** What each item of a list parameter is: its type and that type's limits. */
export type HttpActionListItems =
  | { type: "string"; max_length?: number }
  | { type: "integer"; min?: number; max?: number }
  | { type: "number"; min?: number; max?: number }
  | { type: "date" }
  | { type: "datetime" }
  | { type: "enum"; values: string[] };

export type HttpActionListItemType = HttpActionListItems["type"];

/** The value of a list parameter. The editor keeps text that a number item's input couldn't convert as it was typed. */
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
 * `[]` or `{}`), equals `equals` as JSON, or is missing or null.
 */
export type HttpActionFailureCondition =
  | { path: string }
  | { path: string; equals: unknown }
  | { path: string; absent: true };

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

export type HttpActionDefinition = {
  parameters?: HttpActionParameter[];
  secrets?: string[];
  env?: string[];
  request: HttpActionRequestTemplate;
  response?: HttpActionResponse;
};

export type HttpActionProviderParameter = {
  name?: string;
  description?: string | null;
  required?: boolean;
  hidden?: boolean;
  default?: string | number | boolean | HttpParameterListValue;
  min?: number;
  max?: number;
  max_length?: number;
  values?: string[];
  min_items?: number;
  max_items?: number;
  items?: HttpActionProviderListItems;
};

/** How a template action narrows the limits of a list parameter's items, which the server merges into the template's. */
export type HttpActionProviderListItems = {
  max_length?: number;
  min?: number;
  max?: number;
  values?: string[];
};

export type HttpActionProviderConfigValue = string | number | boolean;

export type HttpActionProviderDefinition = {
  /** `provider/template` */
  template: string;
  config?: Record<string, HttpActionProviderConfigValue>;
  secrets?: Record<string, string>;
  env?: Record<string, string>;
  parameters?: Record<string, HttpActionProviderParameter>;
  timeout_ms?: number;
  sign_identity?: boolean;
  /** How the action narrows its template's cache: `false` keeps no result, and a TTL lowers the template's. */
  cache?: false | HttpActionCache;
};

export type HttpActionStatusValue = "ok" | "needs-setup" | "broken";

export type HttpActionStatus = {
  status: HttpActionStatusValue;
  reasons: string[];
};

type HttpActionBase = {
  id: WritebackActionId;
  name: string;
  description: string | null;
  /** Computed by the server from the definition. */
  parameters?: WritebackParameter[];
  status?: HttpActionStatus;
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

export type HttpRequestAction = HttpActionBase & {
  type: "http_action";
  http_action: HttpActionDefinition;
};

export type HttpProviderAction = HttpActionBase & {
  type: "http_action_provider";
  http_action_provider: HttpActionProviderDefinition;
};

export type HttpAction = HttpRequestAction | HttpProviderAction;

export type HttpActionDraft =
  | { type: "http_action"; http_action: HttpActionDefinition }
  | {
      type: "http_action_provider";
      http_action_provider: HttpActionProviderDefinition;
    };

export type CreateHttpActionRequest = HttpActionDraft & {
  name: string;
  description?: string | null;
  collection_id?: CollectionId | null;
};

export type UpdateHttpActionRequest = {
  id: WritebackActionId;
  name?: string;
  description?: string | null;
  archived?: boolean;
  /** Changing it, as detaching a template action does, needs the other type's definition to be null. */
  type?: HttpActionType;
  http_action?: HttpActionDefinition | null;
  http_action_provider?: HttpActionProviderDefinition | null;
};

export type InvalidateHttpActionCacheResponse = {
  cache_invalidated_at: string;
};

export type ExecuteHttpActionRequest = {
  id: WritebackActionId | BaseEntityId;
  parameters: ParametersForActionExecution;
  /** Sent as `X-Metabase-Request-Id`, the key an HTTP action's upstream deduplicates a submission by. */
  requestId?: string;
};

/** A read of an HTTP action that caches. Its key is the action and the parameters. */
export type QueryHttpActionRequest = {
  id: WritebackActionId | BaseEntityId;
  parameters: ParametersForActionExecution;
  /** The app schema's TTL: a result is kept for the smaller of it and the server's. */
  maxTtlSeconds: number;
  /** Skips the server's stored result and stores a new one, for a superuser only. */
  fresh?: boolean;
  /** Skips the result the frontend keeps, but not the server's. */
  skipMemory?: boolean;
};

export type HttpActionRead = {
  result: ActionExecutionResult;
  /** When the upstream answered, in ms on the browser's clock. */
  fetchedAt: number;
  /** How long after `fetchedAt` the frontend serves the result again: 0 when the server didn't say. */
  ttlSeconds: number;
};

export type ResolveHttpActionRequest = {
  action: HttpActionDraft;
};

export type ResolvedHttpAction = {
  /** The definition the action runs as, its template's for a template action, which an `http_action` may have. */
  http_action: HttpActionDefinition;
  /** The defaults of the provider's env slots that the definition relies on, by env name. */
  env_defaults: Record<string, string>;
};

export type ListHttpActionsRequest = {
  archived?: boolean;
};

export type HttpActionTestParameters = Record<
  string,
  string | number | boolean | null | HttpParameterListValue
>;

export type TestHttpActionRequest = {
  parameters?: HttpActionTestParameters;
} & (
  | { action_id: WritebackActionId; action?: HttpActionDraft }
  | { action: HttpActionDraft; action_id?: never }
);

export type ActionTestResult = {
  request: {
    method: string;
    url: string;
    headers: Record<string, string>;
    body: string | null;
  };
  response?: {
    status: number;
    headers: Record<string, unknown>;
    body: string;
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

export type HttpRequestUsage = {
  id: number;
  name: string;
};

export type HttpRequestEnvUsage = HttpRequestUsage & {
  /** What the item falls back to while the env value isn't set, such as its template's API root. */
  default?: string;
};

export type HttpRequestSecretId = number;

export type HttpRequestSecret =
  | {
      id: HttpRequestSecretId;
      name: string;
      allowed_hosts: string[];
      set: true;
      used_by: HttpRequestUsage[];
      creator?: UserInfo | null;
      creator_id?: UserId | null;
      created_at: string;
      updated_at: string;
    }
  | {
      name: string;
      set: false;
      used_by: HttpRequestUsage[];
    };

export type StoredHttpRequestSecret = Extract<HttpRequestSecret, { set: true }>;

export type CreateHttpRequestSecretRequest = {
  name: string;
  value: string;
  allowed_hosts: string[];
};

/** A PUT that changes `allowed_hosts` must include `value`. */
export type UpdateHttpRequestSecretRequest = {
  id: HttpRequestSecretId;
  name?: string;
  value?: string;
  allowed_hosts?: string[];
};

export type HttpRequestEnvId = number;

export type HttpRequestEnv =
  | {
      id: HttpRequestEnvId;
      name: string;
      value: string;
      set: true;
      used_by: HttpRequestEnvUsage[];
      creator?: UserInfo | null;
      creator_id?: UserId | null;
      created_at: string;
      updated_at: string;
    }
  | {
      name: string;
      set: false;
      used_by: HttpRequestEnvUsage[];
    };

export type StoredHttpRequestEnv = Extract<HttpRequestEnv, { set: true }>;

export type CreateHttpRequestEnvRequest = {
  name: string;
  value: string;
};

export type UpdateHttpRequestEnvRequest = {
  id: HttpRequestEnvId;
  name?: string;
  value?: string;
};

export type ActionProviderSecretSlot = {
  slot: string;
  name: string;
  description: string;
  allowed_hosts: string[];
};

export type ActionProviderEnvSlot = {
  slot: string;
  name: string;
  description: string;
  default?: string;
};

export type ActionProviderTemplate = {
  id: string;
  name: string;
  description: string;
  /** The server refuses a list here: a config value is written into text once. */
  config?: (HttpActionScalarParameter & { name: string })[];
  parameters?: HttpActionParameter[];
  request: Omit<HttpActionRequestTemplate, "timeout_ms" | "sign_identity">;
  response: HttpActionResponse;
  timeout_ms?: number;
  sign_identity?: boolean;
};

export type ActionProvider = {
  id: string;
  name: string;
  icon: string;
  secrets?: ActionProviderSecretSlot[];
  env?: ActionProviderEnvSlot[];
  templates: ActionProviderTemplate[];
};
