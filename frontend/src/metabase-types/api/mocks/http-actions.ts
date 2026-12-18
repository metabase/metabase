import type { BaseEntityId, HttpAction } from "metabase-types/api";

import { createMockEntityId } from "./entity-id";
import { createMockUserInfo } from "./user";

/** The entity id of the service that [[createMockHttpAction]] names. */
const MOCK_HTTP_SERVICE_ENTITY_ID: BaseEntityId = createMockEntityId(
  "crmservicehttpaction1",
);

export const createMockHttpAction = ({
  creator = createMockUserInfo(),
  ...opts
}: Partial<HttpAction> = {}): HttpAction => ({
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
  id: 1,
  name: "requestDiscount",
  http_action: {
    service: MOCK_HTTP_SERVICE_ENTITY_ID,
    request: { method: "POST", path: "/discounts" },
  },
  ...opts,
  type: "http_action",
});
