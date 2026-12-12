import type {
  ActionTestResult,
  HttpAction,
  HttpService,
  StoredHttpRequestSecret,
  StoredHttpRequestVariable,
  UserInfo,
} from "metabase-types/api";

import { createMockEntityId } from "./entity-id";
import { createMockUserInfo } from "./user";

const createMockHttpActionBase = (
  creator: UserInfo,
): Omit<HttpAction, "id" | "name" | "type" | "http_action"> => ({
  entity_id: createMockEntityId(),
  description: null,
  status: { status: "ok", reasons: [] },
  archived: false,
  collection_id: null,
  creator_id: creator.id,
  creator,
  created_at: new Date().toISOString(),
  updated_at: new Date().toISOString(),
  can_write: false,
  cache_invalidated_at: null,
});

/** The entity id of [[createMockHttpService]]'s service, which [[createMockHttpAction]] names. */
export const MOCK_HTTP_SERVICE_ENTITY_ID = createMockEntityId(
  "crmservicehttpaction1",
);

export const createMockHttpAction = ({
  creator = createMockUserInfo(),
  ...opts
}: Partial<HttpAction> = {}): HttpAction => ({
  ...createMockHttpActionBase(creator),
  id: 1,
  name: "requestDiscount",
  http_action: {
    service: MOCK_HTTP_SERVICE_ENTITY_ID,
    request: { method: "POST", path: "/discounts" },
  },
  ...opts,
  type: "http_action",
});

export const createMockHttpService = (
  opts?: Partial<HttpService>,
): HttpService => ({
  id: 1,
  entity_id: MOCK_HTTP_SERVICE_ENTITY_ID,
  name: "CRM",
  description: null,
  builtin: null,
  secrets: [{ name: "crm_api_token", allowed_hosts: ["https://crm.acme.com"] }],
  variables: [{ name: "crm_base_url" }],
  request: {
    url: "{{variables.crm_base_url}}",
    headers: { Authorization: "Bearer {{secrets.crm_api_token}}" },
  },
  response: null,
  created_at: new Date().toISOString(),
  updated_at: new Date().toISOString(),
  action_count: 0,
  status: "ok",
  status_reasons: [],
  ...opts,
});

const createMockActionTestResponse = (
  opts?: Partial<NonNullable<ActionTestResult["response"]>>,
): NonNullable<ActionTestResult["response"]> => ({
  status: 201,
  headers: { "x-request-id": "abc" },
  body: { data: { id: "r_1" } },
  content_type: "application/json",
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
    body: { source: "metabase" },
    content_type: "application/json",
  },
  response: createMockActionTestResponse(),
  result: { request_id: "r_1" },
  ...opts,
});

export const createMockHttpRequestSecret = (
  opts?: Partial<StoredHttpRequestSecret>,
): StoredHttpRequestSecret => ({
  id: 1,
  service_entity_id: MOCK_HTTP_SERVICE_ENTITY_ID,
  name: "crm_api_token",
  allowed_hosts: ["https://crm.acme.com"],
  set: true,
  actions: [],
  created_at: new Date().toISOString(),
  updated_at: new Date().toISOString(),
  ...opts,
});

export const createMockHttpRequestVariable = (
  opts?: Partial<StoredHttpRequestVariable>,
): StoredHttpRequestVariable => ({
  id: 1,
  service_entity_id: MOCK_HTTP_SERVICE_ENTITY_ID,
  name: "crm_base_url",
  value: "https://crm.acme.com",
  set: true,
  actions: [],
  created_at: new Date().toISOString(),
  updated_at: new Date().toISOString(),
  ...opts,
});
