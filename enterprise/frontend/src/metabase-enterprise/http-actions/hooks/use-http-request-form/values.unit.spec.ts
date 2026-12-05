import { checkNotNull } from "metabase/utils/types";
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
    cache: { ttl_seconds: 300 },
  },
};

const TEAM_NAME: HttpActionDefinition = {
  parameters: [{ slug: "team_id", type: "string", required: true }],
  request: {
    method: "POST",
    url: "https://api.linear.app/graphql",
    body: {
      type: "graphql",
      query: "query Team($id: String!) {\n  team(id: $id) { name }\n}",
      variables: { id: "{{params.team_id}}" },
    },
  },
  response: {
    failure_when: [
      { path: "error" },
      { path: "ok", equals: false },
      { path: "data", absent: true },
    ],
  },
};

const AUTH_TEST: HttpActionDefinition = {
  request: { method: "GET", url: "https://slack.com/api/auth.test" },
  response: { failure_when: [] },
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
  it.each([REQUEST_DISCOUNT, TEAM_NAME, AUTH_TEST])(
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

  it("sends a GraphQL query as written, and its variables only when it has some", () => {
    const query = "  query { viewer { id } }\n";
    const values = withBody(toFormValues(""), { type: "graphql", query });

    expect(
      getDefinition(withBody(values, { variables: '{"id": "{{params.id}}"}' }))
        ?.request.body,
    ).toEqual({ type: "graphql", query, variables: { id: "{{params.id}}" } });
    expect(getDefinition(values)?.request.body).toEqual({
      type: "graphql",
      query,
    });
  });

  it("builds failure conditions with trimmed paths and the JSON values they compare with", () => {
    const values = withResponse(toFormValues("", AUTH_TEST), {
      failure_when: [
        { path: " error.code ", kind: "has-value", value: "ignored" },
        { path: "status", kind: "equals", value: ' {"a": [1, "x"]} ' },
      ],
    });

    expect(getDefinition(values)?.response).toEqual({
      failure_when: [
        { path: "error.code" },
        { path: "status", equals: { a: [1, "x"] } },
      ],
    });
  });

  it.each([
    { json: "{" },
    { type: "graphql" as const, variables: "{" },
    { type: "graphql" as const, variables: "[1]" },
  ])("is undefined while the body doesn't parse: %j", (body) => {
    expect(getDefinition(withBody(toFormValues(""), body))).toBeUndefined();
  });

  it.each(["fals", "null"])(
    "is undefined while a condition's value is %j",
    (value) => {
      const values = withResponse(toFormValues("", AUTH_TEST), {
        failure_when: [{ path: "ok", kind: "equals", value }],
      });

      expect(getDefinition(values)).toBeUndefined();
    },
  );

  it("leaves out a cache whose seconds are cleared", () => {
    const values = withResponse(toFormValues("", AUTH_TEST), {
      failure_when: undefined,
      cache: {},
    });

    expect(getDefinition(values)).not.toHaveProperty("response");
  });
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
    response: { result: { id: { type: "string" } }, cache: { ttl_seconds: 5 } },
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

  it("keeps a failure_when, a graphql body and escaped text as stored when another field changes", () => {
    const stored: HttpActionDefinition = {
      request: {
        ...checkNotNull(TEAM_NAME.request),
        headers: { "X-Note": "\\{{as text}}" },
        body: {
          type: "graphql",
          query: "query Team($id: String!) {\n  team(id: $id) { name }\n}",
          variables: { id: "{{params.team_id}}", note: "\\{{literal}}" },
        },
      },
      response: {
        failure_when: [
          { equals: { code: 1 }, path: "error" },
          { path: "data.team", absent: true },
        ],
        result: { name: { path: "data.team.name", type: "string" } },
      },
    };
    const values = withRequest(toFormValues("teamName", stored), {
      timeout_ms: 5000,
    });

    const definition = getDefinition(values, stored);

    expect(definition?.request.body).toBe(stored.request.body);
    expect(definition?.request.headers).toBe(stored.request.headers);
    expect(definition?.response?.failure_when).toBe(
      stored.response?.failure_when,
    );
    expect(definition).toEqual({
      ...stored,
      request: { ...stored.request, timeout_ms: 5000 },
    });
  });

  it("keeps the failure conditions an edit doesn't change as they're stored", () => {
    const stored: HttpActionDefinition = {
      request: { method: "GET", url: "https://slack.com/api/auth.test" },
      response: {
        failure_when: [{ equals: false, path: "ok" }, { path: "error" }],
      },
    };
    const values = toFormValues("authTest", stored);
    const [first, second] = checkNotNull(
      values.http_action.response.failure_when,
    );

    const failureWhen = getDefinition(
      withResponse(values, {
        failure_when: [first, { ...second, path: "error.code" }],
      }),
      stored,
    )?.response?.failure_when;

    expect(failureWhen?.[0]).toBe(stored.response?.failure_when?.[0]);
    expect(failureWhen?.[1]).toEqual({ path: "error.code" });
  });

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
    {
      title:
        "no parameter for an escaped placeholder or one in a GraphQL query",
      request: {
        method: "POST",
        url: "https://api.linear.app/graphql?note=\\{{params.escaped}}",
        body: {
          type: "graphql",
          query: 'query { issue(id: "{{params.in_query}}") { title } }',
          variables: { id: "{{params.id}}", note: "\\{{params.as_text}}" },
        },
      },
      slugs: ["id"],
    },
  ])("adds $title", ({ request, slugs }) => {
    expect(
      getParameterItems(toFormValues("", { request })).map(
        ({ parameter }) => `${parameter.slug}${parameter.required ? "" : "?"}`,
      ),
    ).toEqual(slugs);
  });
});
