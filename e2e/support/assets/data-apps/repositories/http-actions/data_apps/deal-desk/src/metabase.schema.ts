export const requestDiscount = {
  type: "http-action",
  entityId: "2cfpNUk0Pb5sItOz4jVAg",
  name: "requestDiscount",
  parameters: {
    deal_id: { type: "integer", jsType: "number", required: true },
    discount_pct: { type: "number", jsType: "number", required: true },
  },
  result: {
    status: {
      type: "enum",
      jsType: "string",
      values: ["approved", "pending_approval"],
    },
    approved_by: { type: "string", jsType: "string" },
  },
} as const;
