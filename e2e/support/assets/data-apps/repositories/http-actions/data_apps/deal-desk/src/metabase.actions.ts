// Generated from the app's action files by `mb data-app generate-actions <slug>`. Do not edit: change those files and run the command again.
import { defineHttpAction } from "@metabase/embedding-sdk-react/data-app";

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
