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
  cache_invalidated_at: null,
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
  name: "postUpdate",
  description: null,
  status: { status: "ok", reasons: [] },
  archived: false,
  collection_id: null,
  creator_id: creator.id,
  creator,
  created_at: new Date().toISOString(),
  updated_at: new Date().toISOString(),
  can_write: true,
  cache_invalidated_at: null,
  http_action_provider: {
    template: "slack/post_message",
    config: { channel: "C0123456789" },
  },
  ...opts,
  type: "http_action_provider",
});

export const createMockActionProviderTemplate = (
  opts?: Partial<ActionProviderTemplate>,
): ActionProviderTemplate => ({
  id: "post_message",
  name: "Post a message",
  description: "Post a message to a channel, or reply in a thread",
  request: {
    method: "POST",
    url: "{{env.slack_api_url}}/chat.postMessage",
  },
  response: {},
  ...opts,
});

export const createMockActionProvider = (
  opts?: Partial<ActionProvider>,
): ActionProvider => ({
  id: "slack",
  name: "Slack",
  icon: "slack",
  templates: [createMockActionProviderTemplate()],
  ...opts,
});

export const createMockActionTestResponse = (
  opts?: Partial<NonNullable<ActionTestResult["response"]>>,
): NonNullable<ActionTestResult["response"]> => ({
  status: 201,
  headers: { "x-request-id": "abc" },
  body: '{"data":{"id":"r_1"}}',
  truncated: false,
  ...opts,
});

export const createMockActionTestResult = (
  opts?: Partial<ActionTestResult>,
): ActionTestResult => ({
  request: {
    method: "POST",
    url: "https://crm.acme.com/deals/5",
    headers: { Authorization: "Bearer ***" },
    body: '{"source":"metabase"}',
  },
  response: createMockActionTestResponse(),
  result: { request_id: "r_1" },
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
