import { checkNotNull } from "metabase/utils/types";
import type { HttpActionDefinition } from "metabase-types/api";

import {
  getCacheRefusal,
  getHttpActionClientErrors,
  getMissingRequiredMessage,
  getVisibleServerErrors,
} from "./errors";
import type { HttpActionEditorDraft } from "./types";
import {
  getHttpActionDefinition,
  getHttpActionEditorDraft,
  getHttpActionParameterItems,
  setRequestMethod,
} from "./utils";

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

describe("getHttpActionDefinition", () => {
  it("gives back the definition a draft was made from", () => {
    const draft = getHttpActionEditorDraft("requestDiscount", REQUEST_DISCOUNT);

    expect(getHttpActionDefinition(draft)).toEqual(REQUEST_DISCOUNT);
  });

  it("leaves out what a new draft leaves empty", () => {
    const draft = getHttpActionEditorDraft("");

    expect(
      getHttpActionDefinition({
        ...draft,
        request: { ...draft.request, url: "https://crm.acme.com" },
      }),
    ).toEqual({
      request: { method: "POST", url: "https://crm.acme.com" },
    });
  });

  it("sends only the body of the chosen type", () => {
    const draft = getHttpActionEditorDraft("", REQUEST_DISCOUNT);

    expect(
      getHttpActionDefinition({
        ...draft,
        request: {
          ...draft.request,
          bodyType: "form",
          formBody: [
            { name: "note", value: "{{params.reason}}" },
            { name: "", value: "" },
          ],
        },
      })?.request.body,
    ).toEqual({ type: "form", content: { note: "{{params.reason}}" } });
  });

  it("is undefined while the JSON body doesn't parse", () => {
    const draft = getHttpActionEditorDraft("");

    expect(
      getHttpActionDefinition({
        ...draft,
        request: { ...draft.request, jsonBody: "{" },
      }),
    ).toBeUndefined();
  });

  it("sends a GraphQL query as written, and its variables only when it has some", () => {
    const draft = getHttpActionEditorDraft("");
    const query = "  query { viewer { id } }\n";
    const withQuery = {
      ...draft,
      request: { ...draft.request, bodyType: "graphql" as const },
    };

    expect(
      getHttpActionDefinition({
        ...withQuery,
        request: {
          ...withQuery.request,
          graphqlQuery: query,
          graphqlVariables: '{"id": "{{params.id}}"}',
        },
      })?.request.body,
    ).toEqual({
      type: "graphql",
      query,
      variables: { id: "{{params.id}}" },
    });
    expect(
      getHttpActionDefinition({
        ...withQuery,
        request: { ...withQuery.request, graphqlQuery: query },
      })?.request.body,
    ).toEqual({ type: "graphql", query });
  });

  it("is undefined while the GraphQL variables aren't a JSON object", () => {
    const draft = getHttpActionEditorDraft("");
    const withVariables = (graphqlVariables: string) => ({
      ...draft,
      request: {
        ...draft.request,
        bodyType: "graphql" as const,
        graphqlQuery: "{ viewer { id } }",
        graphqlVariables,
      },
    });

    expect(getHttpActionDefinition(withVariables("{"))).toBeUndefined();
    expect(getHttpActionDefinition(withVariables("[1]"))).toBeUndefined();
    expect(getHttpActionDefinition(withVariables("{}"))).toBeDefined();
  });

  it("builds failure_when from rows of a path and what it matches", () => {
    const draft = getHttpActionEditorDraft("", {
      request: { method: "GET", url: "https://slack.com/api/auth.test" },
      response: {
        failure_when: [
          { path: "error" },
          { path: "ok", equals: false },
          { path: "data", absent: true },
        ],
      },
    });

    expect(draft.response.failureWhen).toEqual([
      { path: "error", kind: "has-value", value: "" },
      { path: "ok", kind: "equals", value: "false" },
      { path: "data", kind: "absent", value: "" },
    ]);
    expect(
      getHttpActionDefinition({
        ...draft,
        response: {
          ...draft.response,
          failureWhen: [
            { path: " error.code ", kind: "has-value", value: "ignored" },
            { path: "status", kind: "equals", value: ' {"a": [1, "x"]} ' },
          ],
        },
      })?.response,
    ).toEqual({
      failure_when: [
        { path: "error.code" },
        { path: "status", equals: { a: [1, "x"] } },
      ],
    });
  });

  it("is undefined while a condition's value isn't JSON, or is null", () => {
    const draft = getHttpActionEditorDraft("", {
      request: { method: "GET", url: "https://slack.com/api/auth.test" },
    });
    const withValue = (value: string) => ({
      ...draft,
      response: {
        ...draft.response,
        failureWhen: [{ path: "ok", kind: "equals" as const, value }],
      },
    });

    expect(getHttpActionDefinition(withValue("fals"))).toBeUndefined();
    expect(getHttpActionDefinition(withValue("null"))).toBeUndefined();
    expect(getHttpActionDefinition(withValue("0"))).toBeDefined();
  });

  it("writes an empty failure_when, which replaces a GraphQL default, and none without rows", () => {
    const draft = getHttpActionEditorDraft("", {
      request: { method: "GET", url: "https://slack.com/api/auth.test" },
    });

    expect(draft.response.failureWhen).toBeUndefined();
    expect(
      getHttpActionDefinition({
        ...draft,
        response: { ...draft.response, failureWhen: [] },
      })?.response,
    ).toEqual({ failure_when: [] });
  });
});

describe("getHttpActionDefinition with the stored definition", () => {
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
    response: { result: { id: { type: "string" }, total: "number" } },
  };

  it("writes back each part the draft doesn't change as it's stored", () => {
    const draft = getHttpActionEditorDraft("lookupDeal", STORED);

    expect(
      getHttpActionDefinition(
        { ...draft, request: { ...draft.request, timeoutMs: 5000 } },
        STORED,
      ),
    ).toEqual({
      ...STORED,
      request: { ...STORED.request, timeout_ms: 5000 },
    });
  });

  it("writes back a parameter whose changes are undone as it's stored", () => {
    const draft = getHttpActionEditorDraft("lookupDeal", STORED);
    const parameter = { slug: "deal_id", type: "integer" } as const;

    expect(
      getHttpActionDefinition({ ...draft, parameters: [parameter] }, STORED)
        ?.parameters,
    ).toEqual(STORED.parameters);
  });

  it("writes back an empty stored result when another response key changes", () => {
    const stored: HttpActionDefinition = {
      request: { method: "GET", url: "https://crm.acme.com" },
      response: { error_message: "error.message", result: {} },
    };
    const draft = getHttpActionEditorDraft("lookupDeal", stored);

    expect(
      getHttpActionDefinition(
        {
          ...draft,
          response: { ...draft.response, errorMessage: "errors[0].text" },
        },
        stored,
      )?.response,
    ).toEqual({ error_message: "errors[0].text", result: {} });
  });

  it("writes back an empty stored result when the rest of the response is cleared", () => {
    const stored: HttpActionDefinition = {
      request: { method: "GET", url: "https://crm.acme.com" },
      response: { error_message: "error.message", result: {} },
    };
    const draft = getHttpActionEditorDraft("lookupDeal", stored);

    expect(
      getHttpActionDefinition(
        { ...draft, response: { ...draft.response, errorMessage: "" } },
        stored,
      )?.response,
    ).toEqual({ result: {} });
  });

  it("keeps a failure_when, a graphql body and escaped text as stored when another field changes", () => {
    const stored: HttpActionDefinition = {
      request: {
        method: "POST",
        url: "https://api.linear.app/graphql",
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
    const draft = getHttpActionEditorDraft("teamName", stored);

    const definition = getHttpActionDefinition(
      { ...draft, request: { ...draft.request, timeoutMs: 5000 } },
      stored,
    );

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
    const draft = getHttpActionEditorDraft("authTest", stored);
    const [first, second] = checkNotNull(draft.response.failureWhen);

    const failureWhen = getHttpActionDefinition(
      {
        ...draft,
        response: {
          ...draft.response,
          failureWhen: [first, { ...second, path: "error.code" }],
        },
      },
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
    const draft = getHttpActionEditorDraft("lookupDeal", stored);

    expect(getHttpActionDefinition(draft, stored)?.request.body).toBe(
      stored.request.body,
    );
    expect(
      getHttpActionDefinition(
        { ...draft, request: { ...draft.request, jsonBody: '{"total": 2}' } },
        stored,
      )?.request.body,
    ).toEqual({ type: "json", content: { total: 2 } });
  });
});

describe("setRequestMethod", () => {
  const request = getHttpActionEditorDraft("").request;

  it("starts a new draft as a POST with a JSON body", () => {
    expect(request).toMatchObject({ method: "POST", bodyType: "json" });
  });

  it.each([
    ["GET", "none"],
    ["DELETE", "none"],
    ["PUT", "json"],
    ["PATCH", "json"],
  ] as const)("gives an empty %s a %s body", (method, bodyType) => {
    expect(setRequestMethod(request, method).bodyType).toBe(bodyType);
  });

  it("keeps a body that has content unless the method is GET", () => {
    const withBody = { ...request, jsonBody: '{"a": 1}' };

    expect(setRequestMethod(withBody, "DELETE").bodyType).toBe("json");
    expect(setRequestMethod(withBody, "GET").bodyType).toBe("none");
    expect(setRequestMethod(setRequestMethod(withBody, "GET"), "POST")).toEqual(
      withBody,
    );
  });
});

describe("getHttpActionParameterItems", () => {
  it("adds a parameter for each placeholder that names none, and flags those no placeholder uses", () => {
    const draft = getHttpActionEditorDraft("", {
      parameters: [{ slug: "old", type: "boolean" }],
      request: {
        method: "GET",
        url: "https://crm.acme.com/deals/{{params.deal_id}}",
      },
    });

    expect(getHttpActionParameterItems(draft)).toEqual([
      { parameter: { slug: "old", type: "boolean" }, isUsed: false },
      {
        parameter: { slug: "deal_id", type: "string", required: true },
        isUsed: true,
      },
    ]);
  });

  it("adds an optional parameter for a placeholder that only optional blocks use", () => {
    const draft = getHttpActionEditorDraft("", {
      request: {
        method: "GET",
        url: "https://crm.acme.com/deals/{{params.id}}[[?note={{params.note}}]][[&id={{params.id}}]]",
      },
    });

    expect(
      getHttpActionParameterItems(draft).map(({ parameter }) => parameter),
    ).toEqual([
      { slug: "id", type: "string", required: true },
      { slug: "note", type: "string" },
    ]);
  });

  it("reads the placeholders of a JSON body's values, not its keys", () => {
    const draft = getHttpActionEditorDraft("", {
      request: {
        method: "POST",
        url: "https://crm.acme.com",
        body: {
          type: "json",
          content: { "{{params.key}}": ["{{params.value}}"] },
        },
      },
    });

    expect(
      getHttpActionParameterItems(draft).map(({ parameter }) => parameter.slug),
    ).toEqual(["value"]);
  });

  it("adds no parameter for an escaped placeholder or one in a GraphQL query", () => {
    const draft = getHttpActionEditorDraft("", {
      request: {
        method: "POST",
        url: "https://api.linear.app/graphql?note=\\{{params.escaped}}",
        body: {
          type: "graphql",
          query: 'query { issue(id: "{{params.in_query}}") { title } }',
          variables: { id: "{{params.id}}", note: "\\{{params.as_text}}" },
        },
      },
    });

    expect(
      getHttpActionParameterItems(draft).map(({ parameter }) => parameter.slug),
    ).toEqual(["id"]);
  });
});

describe("getHttpActionClientErrors", () => {
  const draft = getHttpActionEditorDraft("requestDiscount", REQUEST_DISCOUNT);

  it("finds nothing wrong in a valid draft", () => {
    expect(getHttpActionClientErrors(draft)).toEqual({});
  });

  it.each(["1st", "request discount", "request-discount"])(
    "refuses the name %j",
    (name) => {
      expect(getHttpActionClientErrors({ ...draft, name })).toEqual({
        name: "The name must start with a letter and hold only letters, digits and underscores.",
      });
    },
  );

  it("finds the parts a save would refuse, by the key the server uses", () => {
    expect(
      getHttpActionClientErrors({
        ...draft,
        request: {
          ...draft.request,
          jsonBody: "{",
          headers: [
            { name: "X-Key", value: "a" },
            { name: "X-Key", value: "b" },
          ],
        },
        parameters: [
          { slug: "deal_id", type: "integer", hidden: true },
          { slug: "priority", type: "enum", values: [] },
        ],
      }),
    ).toEqual({
      "http_action.request.body": "The body isn't valid JSON.",
      "http_action.request.headers": "Each header needs its own name.",
      "http_action.parameters[0]": "A hidden parameter needs a default.",
      "http_action.parameters[1].values":
        "An enum parameter needs at least one value.",
    });
  });

  it.each<[string, HttpActionEditorDraft, string]>([
    [
      "the timeout",
      { ...draft, request: { ...draft.request, timeoutMs: NaN } },
      "http_action.request.timeout_ms",
    ],
    [
      "a parameter's default",
      {
        ...draft,
        parameters: [{ slug: "deal_id", type: "integer", default: NaN }],
      },
      "http_action.parameters[0].default",
    ],
    [
      "a parameter's minimum",
      {
        ...draft,
        parameters: [{ slug: "discount_pct", type: "number", min: NaN }],
      },
      "http_action.parameters[0].min",
    ],
    [
      "a list item's minimum",
      {
        ...draft,
        parameters: [
          {
            slug: "deal_ids",
            type: "list",
            items: { type: "integer", min: NaN },
          },
        ],
      },
      "http_action.parameters[0].items.min",
    ],
  ])(
    "asks for a number in %s while its text isn't one",
    (_field, nanDraft, key) => {
      expect(getHttpActionClientErrors(nanDraft)).toEqual({
        [key]: "Enter a number.",
      });
    },
  );
});

describe("getHttpActionClientErrors on a GraphQL body and failure conditions", () => {
  const draft = getHttpActionEditorDraft("teamName", {
    request: {
      method: "POST",
      url: "https://api.linear.app/graphql",
      body: { type: "graphql", query: "{ viewer { id } }" },
    },
  });

  it("refuses variables that aren't a JSON object, and leaves the query to the server", () => {
    expect(
      getHttpActionClientErrors({
        ...draft,
        request: {
          ...draft.request,
          graphqlQuery: '{ issue(id: "{{ params.id }}") { title } }',
          graphqlVariables: '"id"',
        },
      }),
    ).toEqual({
      "http_action.request.body.variables":
        "The variables must be a JSON object.",
    });
    expect(
      getHttpActionClientErrors({
        ...draft,
        request: { ...draft.request, graphqlVariables: "{" },
      }),
    ).toEqual({
      "http_action.request.body.variables": "The variables aren't valid JSON.",
    });
  });

  it("asks for a query without counting it as an error", () => {
    const blank = {
      ...draft,
      request: { ...draft.request, graphqlQuery: " " },
    };

    expect(getMissingRequiredMessage(blank)).toBe(
      "The GraphQL body needs a query.",
    );
    expect(getHttpActionClientErrors(blank)).toEqual({});
  });

  it("refuses a condition without a path, and an equals that isn't JSON, or null", () => {
    expect(
      getHttpActionClientErrors({
        ...draft,
        response: {
          ...draft.response,
          failureWhen: [
            { path: "", kind: "has-value", value: "" },
            { path: "ok", kind: "equals", value: "fals" },
            { path: "ok", kind: "equals", value: "null" },
            { path: "ok", kind: "equals", value: " " },
            { path: "ok", kind: "equals", value: "false" },
          ],
        },
      }),
    ).toEqual({
      "http_action.response.failure_when[0].path":
        "Each condition needs a path.",
      "http_action.response.failure_when[1].equals":
        'Enter a JSON value, such as false, 0 or "failed".',
      "http_action.response.failure_when[2].equals":
        "A condition can't equal null. Choose is missing or null instead.",
      "http_action.response.failure_when[3].equals":
        'Enter a JSON value, such as false, 0 or "failed".',
    });
  });
});

describe("getHttpActionClientErrors on rows", () => {
  it("finds the rows that have a value but no name", () => {
    const draft = getHttpActionEditorDraft("requestDiscount", REQUEST_DISCOUNT);

    expect(
      getHttpActionClientErrors({
        ...draft,
        request: {
          ...draft.request,
          query: [
            { name: "source", value: "metabase" },
            { name: "", value: "{{params.deal_id}}" },
            { name: "", value: "" },
          ],
          headers: [{ name: " ", value: "Bearer" }],
        },
        response: {
          ...draft.response,
          result: [{ name: "", path: "data.id", type: "string", values: [] }],
        },
      }),
    ).toEqual({
      "http_action.request.query[1]": "This row needs a name.",
      "http_action.request.headers[0]": "This row needs a name.",
      "http_action.response.result[0]": "This row needs a name.",
    });
  });
});

describe("getMissingRequiredMessage", () => {
  const draft = getHttpActionEditorDraft("requestDiscount", REQUEST_DISCOUNT);

  it("asks for a name, then a URL, without counting them as errors", () => {
    const blank = getHttpActionEditorDraft("");

    expect(getMissingRequiredMessage(blank)).toBe("The action needs a name.");
    expect(getHttpActionClientErrors(blank)).toEqual({});
    expect(
      getMissingRequiredMessage({
        ...draft,
        request: { ...draft.request, url: " " },
      }),
    ).toBe("The request needs a URL.");
    expect(getMissingRequiredMessage(draft)).toBeUndefined();
  });
});

describe("getVisibleServerErrors", () => {
  const draft = getHttpActionEditorDraft("requestDiscount", REQUEST_DISCOUNT);
  const errors = {
    name: "An HTTP action named requestDiscount already exists.",
    "http_action.request.url":
      "The scheme and host of the URL must be literal or come from env values.",
    "http_action.secrets":
      "These placeholders aren't declared in secrets: {{secrets.x}}.",
  };

  it("keeps an error until the part of the draft it is about changes", () => {
    const submitted = { draft, errors };

    expect(getVisibleServerErrors(submitted, draft)).toEqual(errors);
    expect(
      getVisibleServerErrors(submitted, {
        ...draft,
        request: { ...draft.request, url: "https://crm.acme.com" },
      }),
    ).toEqual({ name: errors.name });
    expect(
      getVisibleServerErrors(submitted, { ...draft, secrets: ["x"] }),
    ).toEqual({
      name: errors.name,
      "http_action.request.url": errors["http_action.request.url"],
    });
  });
});

describe("the result cache", () => {
  const LOOKUP_DEAL: HttpActionDefinition = {
    request: {
      method: "GET",
      url: "https://crm.acme.com/deals/{{params.deal_id}}",
    },
    response: { result: { id: "string" } },
  };
  const CACHE_KEY = "http_action.response.cache";

  function getDraftWithCache(
    definition: HttpActionDefinition,
    cacheTtlSeconds: number | undefined,
  ) {
    const draft = getHttpActionEditorDraft("lookupDeal", definition);
    return { ...draft, response: { ...draft.response, cacheTtlSeconds } };
  }

  it("is off by default and saves no cache", () => {
    const draft = getHttpActionEditorDraft("");

    expect(draft.response.cacheTtlSeconds).toBeUndefined();
    expect(
      getHttpActionDefinition({
        ...draft,
        request: { ...draft.request, url: "https://crm.acme.com" },
      }),
    ).not.toHaveProperty("response");
  });

  it("saves response.cache.ttl_seconds, and an action with a cache opens with its seconds", () => {
    expect(
      getHttpActionDefinition(getDraftWithCache(LOOKUP_DEAL, 300))?.response,
    ).toEqual({ result: { id: "string" }, cache: { ttl_seconds: 300 } });
    expect(
      getHttpActionEditorDraft("lookupDeal", {
        ...LOOKUP_DEAL,
        response: { cache: { ttl_seconds: 60 } },
      }).response.cacheTtlSeconds,
    ).toBe(60);
  });

  it("keeps a cache set in git when another response field changes", () => {
    const stored: HttpActionDefinition = {
      ...LOOKUP_DEAL,
      response: { ...LOOKUP_DEAL.response, cache: { ttl_seconds: 300 } },
    };
    const draft = getHttpActionEditorDraft("lookupDeal", stored);

    expect(
      getHttpActionDefinition(
        { ...draft, response: { ...draft.response, errorMessage: "error" } },
        stored,
      )?.response,
    ).toEqual({
      error_message: "error",
      result: { id: "string" },
      cache: { ttl_seconds: 300 },
    });
  });

  it("refuses 0 and 3601 before saving", () => {
    const message = "Enter a whole number of seconds from 1 to 3600.";

    expect(
      getHttpActionClientErrors(getDraftWithCache(LOOKUP_DEAL, 0)),
    ).toEqual({ [CACHE_KEY]: message });
    expect(
      getHttpActionClientErrors(getDraftWithCache(LOOKUP_DEAL, 3601)),
    ).toEqual({ [CACHE_KEY]: message });
    expect(
      getHttpActionClientErrors(getDraftWithCache(LOOKUP_DEAL, NaN)),
    ).toEqual({ [CACHE_KEY]: message });
    expect(
      getHttpActionClientErrors(getDraftWithCache(LOOKUP_DEAL, 1)),
    ).toEqual({});
    expect(
      getHttpActionClientErrors(getDraftWithCache(LOOKUP_DEAL, 3600)),
    ).toEqual({});
  });

  it("refuses a cache while the request uses {{request.id}}, with the reason", () => {
    const { request } = getHttpActionEditorDraft(
      "requestDiscount",
      REQUEST_DISCOUNT,
    );
    const reason =
      "A request that sends {{request.id}}, an idempotency key, can't cache its result.";

    expect(getCacheRefusal(request)).toBe(reason);
    expect(
      getHttpActionClientErrors(getDraftWithCache(REQUEST_DISCOUNT, 300)),
    ).toEqual({ [CACHE_KEY]: reason });
  });

  it.each(["PUT", "PATCH", "DELETE"] as const)(
    "refuses a cache for a %s, with the reason",
    (method) => {
      const draft = getDraftWithCache(
        { request: { method, url: "https://crm.acme.com" } },
        300,
      );
      const reason = `A ${method} request writes, so it can't cache its result.`;

      expect(getCacheRefusal(draft.request)).toBe(reason);
      expect(getHttpActionClientErrors(draft)).toEqual({ [CACHE_KEY]: reason });
    },
  );

  it.each<HttpActionDefinition["request"]["body"]>([
    { type: "graphql", query: "mutation { issueCreate }" },
    { type: "json", content: { a: 1 } },
  ])(
    "leaves the cache of a POST with a %j body to the server, which tells a GraphQL mutation",
    (body) => {
      const draft = getDraftWithCache(
        {
          request: {
            method: "POST",
            url: "https://api.linear.app/graphql",
            body,
          },
        },
        300,
      );

      expect(getCacheRefusal(draft.request)).toBeUndefined();
      expect(getHttpActionClientErrors(draft)).toEqual({});
    },
  );

  it("keeps the save error about the cache until the cache or the request changes", () => {
    const draft = getDraftWithCache(LOOKUP_DEAL, 300);
    const errors = { [CACHE_KEY]: "A PUT request writes." };
    const submitted = { draft, errors };

    expect(
      getVisibleServerErrors(submitted, { ...draft, name: "other" }),
    ).toEqual(errors);
    expect(
      getVisibleServerErrors(submitted, {
        ...draft,
        response: { ...draft.response, cacheTtlSeconds: 60 },
      }),
    ).toEqual({});
    expect(
      getVisibleServerErrors(submitted, {
        ...draft,
        request: { ...draft.request, url: "https://crm.acme.com" },
      }),
    ).toEqual({});
  });
});
