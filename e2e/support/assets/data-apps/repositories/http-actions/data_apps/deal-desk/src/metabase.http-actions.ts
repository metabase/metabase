import { defineHttpAction } from "@metabase/embedding-sdk-react/data-app";

import { schema } from "./metabase.schema";

export const addDealTags = defineHttpAction({
  entity_id: "cjKVq_da8civVM5GaJJaT",
  name: "addDealTags",
  description:
    "Send a list of tags to the echo endpoint, as a repeated query key and as a JSON array",
  type: "http_action",
  http_action: {
    service: schema.services.crm.entityId,
    parameters: [
      {
        slug: "tags",
        type: "list",
        items: { type: "string", max_length: 50 },
        required: true,
      },
    ],
    request: {
      method: "POST",
      path: "/echo/deals/42/tags",
      query: { tag: "{{params.tags}}" },
      body: { type: "json", content: { tags: "{{params.tags}}" } },
    },
    response: {
      result: {
        query: { path: "rawQuery", type: "string" },
        tags: { path: "body.tags", type: "json" },
      },
      // it writes, so it keeps no result of the service's cache
      cache: false,
    },
  },
});

export const getDeal = defineHttpAction({
  entity_id: "ZhmIVEVyR2enkh6OGxWIf",
  name: "getDeal",
  description:
    "Read a deal's name and amount from the test CRM, kept for the service's five minutes",
  type: "http_action",
  http_action: {
    service: schema.services.crm.entityId,
    parameters: [{ slug: "deal_id", type: "integer", required: true }],
    request: {
      method: "GET",
      path: "/api/v2/deals/{{params.deal_id}}",
      query: { fields: "name,amount" },
    },
    response: {
      error_message: "error.message",
      result: { name: "string", amount: "integer" },
    },
  },
});

export const listDealActivity = defineHttpAction({
  entity_id: "5qArm5qgPsmgkiR2ut_Ee",
  name: "listDealActivity",
  description:
    "Read a page of a deal's activity from the echo endpoint, which answers with the page it was asked for",
  type: "http_action",
  http_action: {
    service: schema.services.crm.entityId,
    parameters: [{ slug: "page", type: "integer", required: true, min: 1 }],
    request: {
      method: "GET",
      path: "/echo/deals/42/activity",
      query: { page: "{{params.page}}" },
    },
    response: {
      result: { page: { path: "query.page", type: "string" } },
    },
  },
});

export const postDealUpdate = defineHttpAction({
  entity_id: "2lXHVJYT93B2XGiuHJn3X",
  name: "postDealUpdate",
  description:
    "Post a deal's update through the built-in Slack service; the instance's slack_api_url points it at the echo endpoint",
  type: "http_action",
  http_action: {
    service: schema.services.slack.entityId,
    parameters: [
      { slug: "text", type: "string", required: true, max_length: 40000 },
    ],
    request: {
      method: "POST",
      path: "/chat.postMessage",
      body: {
        type: "json",
        content: { channel: "C0123456789", text: "{{params.text}}" },
      },
    },
  },
});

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
