import fetchMock from "fetch-mock";

// An HTTP action definition, as a Data actions folder's `metabase.http-actions.ts` holds it.
export const REQUEST_DISCOUNT = {
  entity_id: "requestDiscount000001",
  name: "requestDiscount",
  description: "Asks the CRM for a discount on a deal",
  type: "http_action",
  http_action: {
    service: "crmService00000000001",
    parameters: [
      { slug: "deal_id", type: "integer", required: true },
      { slug: "note", type: "string", max_length: 500 },
      { slug: "source", type: "string", hidden: true, default: "app" },
    ],
    request: {
      method: "POST",
      path: "/deals/{{params.deal_id}}/discounts",
      body: {
        type: "json",
        content: { note: "{{params.note}}", source: "{{params.source}}" },
      },
    },
    response: {
      result: { status: { type: "enum", values: ["pending", "granted"] } },
    },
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
