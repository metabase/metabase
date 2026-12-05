export const requestDiscount = {
  type: "http-action",
  entityId: "2cfpNUk0Pb5sItOz4jVAg",
  name: "requestDiscount",
  parameters: {
    deal_id: {
      type: "integer",
      jsType: "number",
      required: true,
    },
    discount_pct: {
      type: "number",
      jsType: "number",
      required: true,
    },
    reason: {
      type: "string",
      jsType: "string",
    },
    priority: {
      type: "enum",
      jsType: "string",
      values: ["low", "normal", "high"],
    },
  },
  result: {
    request_id: {
      type: "string",
      jsType: "string",
    },
    status: {
      type: "enum",
      jsType: "string",
      values: ["approved", "pending_approval"],
    },
    approved_by: {
      type: "string",
      jsType: "string",
    },
  },
} as const;

export const schema = {
  schemaVersion: 4,
  generatedAt: "2026-12-02T00:00:00Z",
  metabase: {
    instanceUrl: "http://localhost:4000",
  },
  tables: {},
  metrics: {},
  httpActions: {
    requestDiscount,
  },
} as const;
