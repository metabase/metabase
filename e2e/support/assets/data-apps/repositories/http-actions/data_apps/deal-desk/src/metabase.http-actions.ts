import { defineHttpAction } from "@metabase/embedding-sdk-react/data-app";

import { schema } from "./metabase.schema";

export const requestDiscount = defineHttpAction({
  entity_id: "2cfpNUk0Pb5sItOz4jVAg",
  name: "requestDiscount",
  description: "Send a discount request to the test CRM for approval",
  type: "http_action",
  http_action: {
    service: schema.services.crm.entityId,
    parameters: [
      { slug: "deal_id", type: "integer", required: true },
      {
        slug: "discount_pct",
        type: "number",
        required: true,
        min: 0,
        // The CRM's own range. It refuses over 50 itself, which the e2e shows as the upstream's message.
        max: 100,
      },
      { slug: "reason", type: "string", max_length: 500 },
      {
        slug: "priority",
        type: "enum",
        values: ["low", "normal", "high"],
        default: "normal",
      },
    ],
    request: {
      method: "POST",
      path: "/api/v2/deals/{{params.deal_id}}/discounts",
      headers: { "X-Idempotency-Key": "{{request.id}}" },
      query: { source: "metabase" },
      body: {
        type: "json",
        content: {
          discount: "{{params.discount_pct}}",
          reason: "{{params.reason}}",
          priority: "{{params.priority}}",
          requested_by: { id: "{{user.id}}", email: "{{user.email}}" },
        },
      },
      timeout_ms: 10000,
    },
    response: {
      success_status: [201],
      error_message: "error.message",
      result: {
        request_id: { path: "id", type: "string" },
        status: { type: "enum", values: ["approved", "pending_approval"] },
        approved_by: "string",
      },
      // it writes, with an idempotency key, so it keeps no result of the service's cache
      cache: false,
    },
  },
});
