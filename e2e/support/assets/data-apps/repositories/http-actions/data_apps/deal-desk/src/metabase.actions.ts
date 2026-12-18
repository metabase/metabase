// Generated from the app's action files by `mb data-app generate-actions <slug>`. Do not edit: change those files and run the command again.
import { defineHttpAction } from "@metabase/embedding-sdk-react/data-app";

export const addDealTags = defineHttpAction({
  entityId: "cjKVq_da8civVM5GaJJaT",
  parameters: {
    tags: {
      type: "list",
      required: true,
      items: { type: "string" },
    },
  },
  result: { query: "string", tags: "json" },
});

export const getDeal = defineHttpAction({
  entityId: "ZhmIVEVyR2enkh6OGxWIf",
  parameters: {
    deal_id: { type: "integer", required: true },
  },
  result: { amount: "integer", name: "string" },
});

export const listDealActivity = defineHttpAction({
  entityId: "5qArm5qgPsmgkiR2ut_Ee",
  parameters: {
    page: { type: "integer", required: true },
  },
  result: { page: "string" },
});

export const postDealUpdate = defineHttpAction({
  entityId: "2lXHVJYT93B2XGiuHJn3X",
  parameters: {
    text: { type: "string", required: true },
  },
});

export const requestDiscount = defineHttpAction({
  entityId: "2cfpNUk0Pb5sItOz4jVAg",
  parameters: {
    deal_id: { type: "integer", required: true },
    discount_pct: { type: "number", required: true },
    reason: { type: "string" },
    priority: { type: "enum", values: ["low", "normal", "high"] },
  },
  result: {
    approved_by: "string",
    request_id: "string",
    status: { type: "enum", values: ["approved", "pending_approval"] },
  },
});
