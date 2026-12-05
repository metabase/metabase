export const addDealTags = {
  type: "http-action",
  entityId: "cjKVq_da8civVM5GaJJaT",
  name: "addDealTags",
  parameters: {
    tags: {
      type: "list",
      items: { type: "string", jsType: "string" },
      required: true,
    },
  },
  result: {
    query: { type: "string", jsType: "string" },
    tags: { type: "json", jsType: "unknown" },
  },
} as const;

export const getDeal = {
  type: "http-action",
  entityId: "ZhmIVEVyR2enkh6OGxWIf",
  name: "getDeal",
  parameters: {
    deal_id: { type: "integer", jsType: "number", required: true },
  },
  result: {
    name: { type: "string", jsType: "string" },
    amount: { type: "integer", jsType: "number" },
  },
  cache: { ttlSeconds: 300 },
} as const;

export const listDealActivity = {
  type: "http-action",
  entityId: "5qArm5qgPsmgkiR2ut_Ee",
  name: "listDealActivity",
  parameters: {
    page: { type: "integer", jsType: "number", required: true },
  },
  result: {
    page: { type: "string", jsType: "string" },
  },
  cache: { ttlSeconds: 300 },
} as const;

export const postDealUpdate = {
  type: "http-action",
  entityId: "2lXHVJYT93B2XGiuHJn3X",
  name: "postDealUpdate",
  parameters: {
    text: { type: "string", jsType: "string", required: true },
  },
  result: {},
} as const;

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
