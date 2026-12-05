import type {
  HttpActionDefinition,
  HttpRequestMethod,
} from "metabase-types/api";

import { getCacheRefusal, getMissing, getRequestClientErrors } from "./errors";
import type { HttpRequestFormValues } from "./types";
import { toFormValues } from "./values";

const LOOKUP_DEAL: HttpActionDefinition = {
  parameters: [{ slug: "deal_id", type: "integer", required: true }],
  request: {
    method: "GET",
    url: "https://crm.acme.com/deals/{{params.deal_id}}",
  },
};

const VALUES = toFormValues("lookupDeal", LOOKUP_DEAL);

type Edit = (values: HttpRequestFormValues) => void;

/** `VALUES` with `edit` made to a copy. */
function edited(edit: Edit): HttpRequestFormValues {
  const values = structuredClone(VALUES);
  edit(values);
  return values;
}

describe("getRequestClientErrors", () => {
  it("finds nothing wrong in valid values, or in what is only missing", () => {
    expect(getRequestClientErrors(VALUES)).toEqual({});
    expect(getRequestClientErrors(toFormValues(""))).toEqual({});
    expect(
      getRequestClientErrors(
        edited((values) => {
          values.http_action.request.body = {
            ...values.http_action.request.body,
            type: "graphql",
            query: " ",
          };
        }),
      ),
    ).toEqual({});
  });

  it.each(["1st", "request discount", "request-discount"])(
    "refuses the name %j",
    (name) => {
      expect(getRequestClientErrors({ ...VALUES, name })).toEqual({
        name: "The name must start with a letter and hold only letters, digits and underscores.",
      });
    },
  );

  it.each<[string, Edit, Record<string, string>]>([
    [
      "a JSON body that doesn't parse",
      ({ http_action: { request } }) => {
        request.body = { ...request.body, type: "json", json: "{" };
      },
      { "http_action.request.body": "The body isn't valid JSON." },
    ],
    [
      "GraphQL variables that aren't a JSON object",
      ({ http_action: { request } }) => {
        request.body = { ...request.body, type: "graphql", variables: '"id"' };
      },
      {
        "http_action.request.body.variables":
          "The variables must be a JSON object.",
      },
    ],
    [
      "GraphQL variables that don't parse",
      ({ http_action: { request } }) => {
        request.body = { ...request.body, type: "graphql", variables: "{" };
      },
      {
        "http_action.request.body.variables":
          "The variables aren't valid JSON.",
      },
    ],
    [
      "repeated names, at their list",
      ({ http_action: { request, response } }) => {
        request.headers = [
          { name: "X-Key", value: "a" },
          { name: " X-Key ", value: "b" },
        ];
        request.query = [
          { name: "a", value: "" },
          { name: "a", value: "" },
        ];
        request.body = {
          ...request.body,
          type: "form",
          form: [
            { name: "a", value: "" },
            { name: "a", value: "" },
          ],
        };
        response.result = [
          { name: "id", path: "", type: "string", values: [] },
          { name: "id", path: "", type: "string", values: [] },
        ];
      },
      {
        "http_action.request.headers": "Each header needs its own name.",
        "http_action.request.query": "Each query parameter needs its own name.",
        "http_action.request.body.form": "Each form field needs its own name.",
        "http_action.response.result": "Each result field needs its own name.",
      },
    ],
    [
      "rows that have a value but no name, at the row",
      ({ http_action: { request, response } }) => {
        request.query = [
          { name: "source", value: "metabase" },
          { name: "", value: "{{params.deal_id}}" },
          { name: "", value: "" },
        ];
        request.headers = [{ name: " ", value: "Bearer" }];
        response.result = [
          { name: "", path: "data.id", type: "string", values: [] },
          { name: "", path: "", type: "enum", values: ["a"] },
          { name: "", path: "", type: "string", values: [] },
        ];
      },
      {
        "http_action.request.query[1]": "This row needs a name.",
        "http_action.request.headers[0]": "This row needs a name.",
        "http_action.response.result[0]": "This row needs a name.",
        "http_action.response.result[1]": "This row needs a name.",
      },
    ],
    [
      "an equals that isn't JSON, or is null, but not a condition without a path",
      ({ http_action: { response } }) => {
        response.failure_when = [
          { path: "", kind: "has-value", value: "" },
          { path: "ok", kind: "equals", value: "fals" },
          { path: "ok", kind: "equals", value: "null" },
          { path: "ok", kind: "equals", value: " " },
          { path: "ok", kind: "equals", value: "false" },
        ];
      },
      {
        "http_action.response.failure_when[1].equals":
          'Enter a JSON value, such as false, 0 or "failed".',
        "http_action.response.failure_when[2].equals":
          "A condition can't equal null. Choose is missing or null instead.",
        "http_action.response.failure_when[3].equals":
          'Enter a JSON value, such as false, 0 or "failed".',
      },
    ],
    [
      "a number input's text that isn't a number, wherever it is",
      ({ http_action }) => {
        http_action.request.timeout_ms = NaN;
        http_action.response.cache = { ttl_seconds: NaN };
        http_action.parameters = [
          { slug: "deal_id", type: "integer", default: NaN },
          { slug: "ids", type: "list", items: { type: "integer", min: NaN } },
        ];
      },
      {
        "http_action.request.timeout_ms": "Enter a number.",
        "http_action.response.cache.ttl_seconds": "Enter a number.",
        "http_action.parameters[0].default": "Enter a number.",
        "http_action.parameters[1].items.min": "Enter a number.",
      },
    ],
    [
      "nothing the server checks: a hidden parameter without a default, an enum without values, a cache too long",
      ({ http_action }) => {
        http_action.parameters = [
          { slug: "deal_id", type: "integer", hidden: true },
          { slug: "tier", type: "enum", values: [] },
        ];
        http_action.response.cache = { ttl_seconds: 3601 };
      },
      {},
    ],
  ])("refuses %s", (_title, edit, errors) => {
    expect(getRequestClientErrors(edited(edit))).toEqual(errors);
  });
});

describe("getMissing", () => {
  it.each<[string, Edit, ReturnType<typeof getMissing>]>([
    ["nothing", () => undefined, { save: undefined, test: undefined }],
    [
      "a name, which only a save needs",
      (values) => {
        values.name = " ";
      },
      { save: "The action needs a name.", test: undefined },
    ],
    [
      "a URL",
      ({ http_action }) => {
        http_action.request.url = " ";
      },
      { save: "The request needs a URL.", test: "The request needs a URL." },
    ],
    [
      "a GraphQL query",
      ({ http_action: { request } }) => {
        request.body = { ...request.body, type: "graphql", query: "" };
      },
      {
        save: "The GraphQL body needs a query.",
        test: "The GraphQL body needs a query.",
      },
    ],
  ])("says what's missing: %s", (_title, edit, missing) => {
    expect(getMissing(edited(edit))).toEqual(missing);
  });
});

describe("getCacheRefusal", () => {
  function getRefusal(method: HttpRequestMethod, url = "https://crm.acme.com") {
    return getCacheRefusal({ ...VALUES.http_action.request, method, url });
  }

  it("refuses a cache while the request uses {{request.id}}, even escaped elsewhere", () => {
    expect(getRefusal("GET", "https://x.test?key={{request.id}}")).toBe(
      "A request that sends {{request.id}}, an idempotency key, can't cache its result.",
    );
    expect(getRefusal("GET", "https://x.test?key=\\{{request.id}}")).toBe(
      undefined,
    );
  });

  it.each(["PUT", "PATCH", "DELETE"] as const)(
    "refuses a cache for a %s",
    (method) => {
      expect(getRefusal(method)).toBe(
        `A ${method} request writes, so it can't cache its result.`,
      );
    },
  );

  it.each(["GET", "POST"] as const)(
    "leaves the cache of a %s to the server, which tells a GraphQL mutation",
    (method) => {
      expect(getRefusal(method)).toBeUndefined();
    },
  );
});
