import type { HttpActionDefinition } from "metabase-types/api";

import type {
  BodyValues,
  HttpRequestFormValues,
  RequestValues,
  ResponseValues,
} from "./types";
import {
  getParameterItems,
  setMethod,
  toFormValues,
  toRequestDraft,
} from "./values";

const REQUEST_DISCOUNT: HttpActionDefinition = {
  parameters: [
    { slug: "deal_id", type: "integer", required: true },
    { slug: "discount_pct", type: "number", required: true, min: 0, max: 50 },
    { slug: "reason", type: "string", max_length: 500 },
    {
      slug: "priority",
      type: "enum",
      values: ["low", "normal", "high"],
      default: "normal",
    },
  ],
  secrets: ["crm_api_token"],
  env: ["crm_base_url"],
  request: {
    method: "POST",
    url: "{{env.crm_base_url}}/api/v2/deals/{{params.deal_id}}/discounts",
    headers: {
      Authorization: "Bearer {{secrets.crm_api_token}}",
      "X-Idempotency-Key": "{{request.id}}",
    },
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
    sign_identity: true,
  },
  response: {
    success_status: [200, 201],
    error_message: "error.message",
    result: {
      request_id: { path: "id", type: "string" },
      status: { type: "enum", values: ["approved", "pending_approval"] },
      total: "number",
    },
  },
};

function withRequest(
  values: HttpRequestFormValues,
  request: Partial<RequestValues>,
): HttpRequestFormValues {
  const { http_action } = values;
  return {
    ...values,
    http_action: {
      ...http_action,
      request: { ...http_action.request, ...request },
    },
  };
}

function withBody(
  values: HttpRequestFormValues,
  body: Partial<BodyValues>,
): HttpRequestFormValues {
  return withRequest(values, {
    body: { ...values.http_action.request.body, ...body },
  });
}

function withResponse(
  values: HttpRequestFormValues,
  response: Partial<ResponseValues>,
): HttpRequestFormValues {
  const { http_action } = values;
  return {
    ...values,
    http_action: {
      ...http_action,
      response: { ...http_action.response, ...response },
    },
  };
}

/** The definition `values` save, with the parts that mean what they do in `stored` written as stored. */
function getDefinition(
  values: HttpRequestFormValues,
  stored?: HttpActionDefinition,
) {
  const savedValues =
    stored !== undefined ? toFormValues(values.name, stored) : values;
  return toRequestDraft(values, savedValues, stored)?.http_action;
}

describe("toFormValues and toRequestDraft", () => {
  it.each([REQUEST_DISCOUNT])(
    "gives back the definition the values were made from %#",
    (definition) => {
      expect(getDefinition(toFormValues("action", definition))).toEqual(
        definition,
      );
    },
  );

  it("leaves out what new values leave empty", () => {
    const values = withRequest(toFormValues(""), {
      url: " https://crm.acme.com ",
    });

    expect(values.http_action.request).toMatchObject({
      method: "POST",
      body: { type: "json" },
    });
    expect(getDefinition(values)).toEqual({
      request: { method: "POST", url: "https://crm.acme.com" },
    });
  });

  it("sends only the body of the chosen type, and builds rows into a map without unnamed rows", () => {
    const values = withBody(toFormValues("", REQUEST_DISCOUNT), {
      type: "form",
      form: [
        { name: " note ", value: "{{params.reason}}" },
        { name: "", value: "" },
      ],
    });

    expect(getDefinition(values)?.request.body).toEqual({
      type: "form",
      content: { note: "{{params.reason}}" },
    });
  });

  it.each([{ json: "{" }])(
    "is undefined while the body doesn't parse: %j",
    (body) => {
      expect(getDefinition(withBody(toFormValues(""), body))).toBeUndefined();
    },
  );
});

describe("toRequestDraft with the stored definition", () => {
  const STORED: HttpActionDefinition = {
    parameters: [
      {
        slug: "deal_id",
        type: "integer",
        name: "",
        description: null,
        required: false,
        hidden: false,
      },
    ],
    secrets: [],
    env: [],
    request: {
      method: "POST",
      url: "https://crm.acme.com/deals/{{params.deal_id}} ",
      headers: {},
      query: {},
      body: { type: "none" },
      sign_identity: false,
    },
    response: { result: { id: { type: "string" } } },
  };

  it("writes back each part the values don't change as it's stored", () => {
    const values = withRequest(toFormValues("lookupDeal", STORED), {
      timeout_ms: 5000,
    });

    expect(getDefinition(values, STORED)).toEqual({
      ...STORED,
      request: { ...STORED.request, timeout_ms: 5000 },
    });
  });

  it("writes back a parameter whose changes are undone as it's stored", () => {
    const values = toFormValues("lookupDeal", STORED);

    expect(
      getDefinition(
        {
          ...values,
          http_action: {
            ...values.http_action,
            parameters: [{ slug: "deal_id", type: "integer" }],
          },
        },
        STORED,
      )?.parameters,
    ).toEqual(STORED.parameters);
  });

  it.each([
    {
      error_message: "errors[0].text",
      response: { error_message: "errors[0].text", result: {} },
    },
    { error_message: "", response: { result: {} } },
  ])(
    "writes back an empty stored result when the error message becomes $error_message",
    ({ error_message, response }) => {
      const stored: HttpActionDefinition = {
        request: { method: "GET", url: "https://crm.acme.com" },
        response: { error_message: "error.message", result: {} },
      };
      const values = withResponse(toFormValues("lookupDeal", stored), {
        error_message,
      });

      expect(getDefinition(values, stored)?.response).toEqual(response);
    },
  );

  it("writes back a JSON body that isn't edited as it's stored, and parses one that is", () => {
    const stored: HttpActionDefinition = {
      request: {
        method: "POST",
        url: "https://crm.acme.com",
        body: { type: "json", content: { total: 1.5, items: [{ id: 1 }] } },
      },
    };
    const values = toFormValues("lookupDeal", stored);

    expect(getDefinition(values, stored)?.request.body).toBe(
      stored.request.body,
    );
    expect(
      getDefinition(withBody(values, { json: '{"total": 2}' }), stored)?.request
        .body,
    ).toEqual({ type: "json", content: { total: 2 } });
  });
});

describe("setMethod", () => {
  const { request } = toFormValues("").http_action;

  it.each([
    ["GET", "none"],
    ["DELETE", "none"],
    ["PUT", "json"],
    ["PATCH", "json"],
  ] as const)("gives an empty %s a %s body", (method, type) => {
    expect(setMethod(request, method).body.type).toBe(type);
  });

  it("keeps a body that has content unless the method is GET", () => {
    const withContent = { ...request, body: { ...request.body, json: "{}" } };

    expect(setMethod(withContent, "DELETE").body.type).toBe("json");
    expect(setMethod(withContent, "GET").body.type).toBe("none");
    expect(setMethod(setMethod(withContent, "GET"), "POST")).toEqual(
      withContent,
    );
  });
});

describe("getParameterItems", () => {
  it("adds a parameter for each placeholder that names none, and flags those no placeholder uses", () => {
    const values = toFormValues("", {
      parameters: [{ slug: "old", type: "boolean" }],
      request: {
        method: "GET",
        url: "https://crm.acme.com/deals/{{params.deal_id}}",
      },
    });

    expect(getParameterItems(values)).toEqual([
      { parameter: { slug: "old", type: "boolean" }, isUsed: false },
      {
        parameter: { slug: "deal_id", type: "string", required: true },
        isUsed: true,
      },
    ]);
  });

  it.each<{
    title: string;
    request: HttpActionDefinition["request"];
    slugs: string[];
  }>([
    {
      title: "an optional parameter for a placeholder only optional blocks use",
      request: {
        method: "GET",
        url: "https://crm.acme.com/deals/{{params.id}}[[?note={{params.note}}]][[&id={{params.id}}]]",
      },
      slugs: ["id", "note?"],
    },
    {
      title: "parameters for a JSON body's values, not its keys",
      request: {
        method: "POST",
        url: "https://crm.acme.com",
        body: {
          type: "json",
          content: { "{{params.key}}": ["{{params.value}}"] },
        },
      },
      slugs: ["value"],
    },
  ])("adds $title", ({ request, slugs }) => {
    expect(
      getParameterItems(toFormValues("", { request })).map(
        ({ parameter }) => `${parameter.slug}${parameter.required ? "" : "?"}`,
      ),
    ).toEqual(slugs);
  });
});
