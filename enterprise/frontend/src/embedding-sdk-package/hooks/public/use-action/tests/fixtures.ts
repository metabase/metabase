// The data app schema's entries for HTTP actions, as the schema generator writes them.
export const REQUEST_DISCOUNT = {
  type: "http-action",
  entityId: "requestDiscount000001",
  name: "requestDiscount",
  parameters: {
    deal_id: { type: "integer", jsType: "number", required: true },
  },
  result: {
    status: { type: "enum", jsType: "string", values: ["pending", "granted"] },
  },
} as const;

export type ExecuteResponse = {
  status: number;
  body: Record<string, unknown>;
};
