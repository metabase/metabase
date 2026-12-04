import type { WritebackActionId, WritebackParameter } from "./actions";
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
    });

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

export type HttpActionResponse = {
  success_status?: number[];
  error_message?: string;
  /** With a `graphql` body, `[{path: "errors"}]` when absent; a list of the action's own, empty included, replaces it. */
  failure_when?: HttpActionFailureCondition[];
  result?: Record<string, HttpActionResultField>;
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
  default?: string | number | boolean;
  min?: number;
  max?: number;
  max_length?: number;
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

export type HttpProviderActionDraft = Extract<
  HttpActionDraft,
  { type: "http_action_provider" }
>;

export type ResolveHttpActionRequest = {
  action: HttpProviderActionDraft;
};

export type ResolvedHttpAction = {
  /** The definition the template resolves to, which an action of type `http_action` may have as it is. */
  http_action: HttpActionDefinition;
  /** The defaults of the provider's env slots that the definition relies on, by env name. */
  env_defaults: Record<string, string>;
};

export type ListHttpActionsRequest = {
  archived?: boolean;
};

export type HttpActionTestParameters = Record<
  string,
  string | number | boolean | null
>;

export type TestHttpActionRequest = {
  parameters?: HttpActionTestParameters;
} & (
  | { action_id: WritebackActionId; action?: never }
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
  config?: (HttpActionParameter & { name: string })[];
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
