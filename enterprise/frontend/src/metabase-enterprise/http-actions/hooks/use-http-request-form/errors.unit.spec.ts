import type { HttpActionDefinition } from "metabase-types/api";

import { getMissing, getRequestClientErrors } from "./errors";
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
      "a number input's text that isn't a number, wherever it is",
      ({ http_action }) => {
        http_action.request.timeout_ms = NaN;
        http_action.parameters = [
          { slug: "deal_id", type: "integer", default: NaN },
        ];
      },
      {
        "http_action.request.timeout_ms": "Enter a number.",
        "http_action.parameters[0].default": "Enter a number.",
      },
    ],
    [
      "nothing the server checks: a hidden parameter without a default, an enum without values",
      ({ http_action }) => {
        http_action.parameters = [
          { slug: "deal_id", type: "integer", hidden: true },
          { slug: "tier", type: "enum", values: [] },
        ];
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
  ])("says what's missing: %s", (_title, edit, missing) => {
    expect(getMissing(edited(edit))).toEqual(missing);
  });
});
