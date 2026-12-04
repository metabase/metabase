import type {
  ActionProvider,
  ActionProviderTemplate,
  ActionTestResult,
  HttpProviderAction,
  HttpRequestAction,
  StoredHttpRequestEnv,
  StoredHttpRequestSecret,
} from "metabase-types/api";

import { createMockEntityId } from "./entity-id";
import { createMockUserInfo } from "./user";

export const createMockHttpRequestAction = ({
  creator = createMockUserInfo(),
  ...opts
}: Partial<HttpRequestAction> = {}): HttpRequestAction => ({
  id: 1,
  entity_id: createMockEntityId(),
  name: "requestDiscount",
  description: null,
  status: { status: "ok", reasons: [] },
  archived: false,
  collection_id: null,
  creator_id: creator.id,
  creator,
  created_at: new Date().toISOString(),
  updated_at: new Date().toISOString(),
  can_write: true,
  http_action: {
    request: { method: "POST", url: "https://crm.acme.com/discounts" },
  },
  ...opts,
  type: "http_action",
});

export const createMockHttpProviderAction = ({
  creator = createMockUserInfo(),
  ...opts
}: Partial<HttpProviderAction> = {}): HttpProviderAction => ({
  id: 2,
  entity_id: createMockEntityId(),
  name: "fileBugReport",
  description: null,
  status: { status: "ok", reasons: [] },
  archived: false,
  collection_id: null,
  creator_id: creator.id,
  creator,
  created_at: new Date().toISOString(),
  updated_at: new Date().toISOString(),
  can_write: true,
  http_action_provider: {
    template: "github/create_issue",
    config: { owner: "acme", repo: "app" },
  },
  ...opts,
  type: "http_action_provider",
});

export const createMockActionProviderTemplate = (
  opts?: Partial<ActionProviderTemplate>,
): ActionProviderTemplate => ({
  id: "create_issue",
  name: "Create an issue",
  description: "Open an issue in a repository",
  request: {
    method: "POST",
    url: "{{env.github_api_url}}/repos/{{config.owner}}/{{config.repo}}/issues",
  },
  response: {},
  ...opts,
});

export const createMockActionProvider = (
  opts?: Partial<ActionProvider>,
): ActionProvider => ({
  id: "github",
  name: "GitHub",
  icon: "github",
  templates: [createMockActionProviderTemplate()],
  ...opts,
});

export const createMockActionTestResult = (
  opts?: Partial<ActionTestResult>,
): ActionTestResult => ({
  request: {
    method: "POST",
    url: "https://crm.acme.com/discounts",
    headers: {},
    body: null,
  },
  response: {
    status: 200,
    headers: { "content-type": "application/json" },
    body: "{}",
    truncated: false,
  },
  result: {},
  ...opts,
});

export const createMockHttpRequestSecret = (
  opts?: Partial<StoredHttpRequestSecret>,
): StoredHttpRequestSecret => ({
  id: 1,
  name: "crm_api_token",
  allowed_hosts: ["https://crm.acme.com"],
  set: true,
  used_by: [],
  created_at: new Date().toISOString(),
  updated_at: new Date().toISOString(),
  ...opts,
});

export const createMockHttpRequestEnv = (
  opts?: Partial<StoredHttpRequestEnv>,
): StoredHttpRequestEnv => ({
  id: 1,
  name: "crm_base_url",
  value: "https://crm.acme.com",
  set: true,
  used_by: [],
  created_at: new Date().toISOString(),
  updated_at: new Date().toISOString(),
  ...opts,
});
