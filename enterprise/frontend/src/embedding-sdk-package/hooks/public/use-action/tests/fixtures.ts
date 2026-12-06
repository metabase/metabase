import fetchMock from "fetch-mock";

// The data app schema's entries for HTTP actions, as the schema generator writes them.
export const REQUEST_DISCOUNT = {
  type: "http-action",
  entityId: "requestDiscount000001",
  name: "requestDiscount",
  parameters: {
    deal_id: { type: "integer", jsType: "number", required: true },
    note: { type: "string", jsType: "string" },
  },
  result: {
    status: { type: "enum", jsType: "string", values: ["pending", "granted"] },
  },
} as const;

export type ExecuteResponse = {
  status: number;
  body: Record<string, unknown>;
};

export function respondInOrder(
  path: string,
  responses: (ExecuteResponse | Promise<ExecuteResponse>)[],
) {
  const pending = [...responses];
  fetchMock.post(path, () => {
    const response = pending.shift();
    if (response === undefined) {
      throw new Error(`No response left for ${path}`);
    }
    return response;
  });
}
