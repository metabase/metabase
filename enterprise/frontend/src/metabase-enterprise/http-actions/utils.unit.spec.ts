import type { HttpActionRequest } from "metabase-types/api";
import { MOCK_HTTP_SERVICE_ENTITY_ID } from "metabase-types/api/mocks";

import {
  getParameterItems,
  getUrlWithoutScheme,
  scanPlaceholders,
} from "./utils";

describe("getParameterItems", () => {
  it.each<{
    title: string;
    request: HttpActionRequest;
    slugs: string[];
  }>([
    {
      title: "an optional parameter for a placeholder only optional blocks use",
      request: {
        method: "GET",
        path: "/deals/{{params.id}}[[?note={{params.note}}]][[&id={{params.id}}]]",
      },
      slugs: ["id", "note?"],
    },
    {
      title: "parameters for a JSON body's values, not its keys",
      request: {
        method: "POST",
        body: {
          type: "json",
          content: { "{{params.key}}": ["{{params.value}}"] },
        },
      },
      slugs: ["value"],
    },
  ])("adds $title", ({ request, slugs }) => {
    expect(
      getParameterItems({ service: MOCK_HTTP_SERVICE_ENTITY_ID, request }).map(
        ({ parameter }) => `${parameter.slug}${parameter.required ? "" : "?"}`,
      ),
    ).toEqual(slugs);
  });

  it("keeps the parameters it has first, and marks those no placeholder uses", () => {
    expect(
      getParameterItems({
        service: MOCK_HTTP_SERVICE_ENTITY_ID,
        parameters: [
          { slug: "legacy", type: "string" },
          { slug: "deal_id", type: "integer", required: true },
        ],
        request: {
          method: "POST",
          path: "/deals/{{params.deal_id}}",
          query: { note: "{{params.note}}" },
          headers: { "X-Source": "{{params.source}}" },
          body: { type: "form", content: { reason: "{{params.reason}}" } },
        },
      }).map(({ parameter, isUsed }) => [parameter.slug, isUsed]),
    ).toEqual([
      ["legacy", false],
      ["deal_id", true],
      ["note", true],
      ["source", true],
      ["reason", true],
    ]);
  });
});

describe("getUrlWithoutScheme", () => {
  it.each([
    ["https://slack.com/api", "slack.com/api"],
    ["http://localhost:4600/slack", "localhost:4600/slack"],
    ["{{env.crm_url}}/deals", "{{env.crm_url}}/deals"],
  ])("drops the scheme of %s", (url, withoutScheme) => {
    expect(getUrlWithoutScheme(url)).toBe(withoutScheme);
  });
});

describe("scanPlaceholders", () => {
  it("finds each parameter, secret and env name once, in order", () => {
    expect(
      scanPlaceholders([
        "{{env.crm_url}}/deals/{{params.deal_id}}[[?note={{ params.note }}]]",
        "Bearer {{secrets.crm_token}}",
        "{{params.deal_id}} by {{user.email}} as {{ request.id }}",
      ]),
    ).toEqual({
      params: ["deal_id", "note"],
      secrets: ["crm_token"],
      env: ["crm_url"],
    });
  });

  it("ignores a placeholder that isn't closed", () => {
    expect(scanPlaceholders(["{{params.deal_id"])).toEqual({
      params: [],
      secrets: [],
      env: [],
    });
  });

  it.each([
    {
      title: "a block hides its placeholders only when asked to",
      templates: ["[[?key={{request.id}}&id={{params.id}}]]"],
      params: ["id"],
    },
  ])("$title", ({ templates, params }) => {
    expect(scanPlaceholders(templates)).toMatchObject({ params });
  });
});
