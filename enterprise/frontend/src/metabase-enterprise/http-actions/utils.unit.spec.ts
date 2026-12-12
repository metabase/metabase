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
    {
      title:
        "no parameter for an escaped placeholder or one in a GraphQL query",
      request: {
        method: "POST",
        path: "/graphql/\\{{params.escaped}}",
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
    ["{{variables.crm_url}}/deals", "{{variables.crm_url}}/deals"],
  ])("drops the scheme of %s", (url, withoutScheme) => {
    expect(getUrlWithoutScheme(url)).toBe(withoutScheme);
  });
});

describe("scanPlaceholders", () => {
  it("finds each parameter, secret and variable name once, in order", () => {
    expect(
      scanPlaceholders([
        "{{variables.crm_url}}/deals/{{params.deal_id}}[[?note={{ params.note }}]]",
        "Bearer {{secrets.crm_token}}",
        "{{params.deal_id}} by {{user.email}} as {{ request.id }}",
      ]),
    ).toEqual({
      params: ["deal_id", "note"],
      secrets: ["crm_token"],
      variables: ["crm_url"],
    });
  });

  it("ignores a placeholder that isn't closed", () => {
    expect(scanPlaceholders(["{{params.deal_id"])).toEqual({
      params: [],
      secrets: [],
      variables: [],
    });
  });

  it.each([
    {
      title:
        "an odd run of backslashes before a pair makes it text, and two backslashes are one",
      templates: [
        "\\{{params.escaped}} \\\\{{params.after_backslash}}",
        "\\\\\\{{params.escaped_after_backslash}} \\{{{params.braces}}",
        "{{params.closed\\}} \\{{request.id}}",
      ],
      params: ["after_backslash"],
    },
    {
      title: "an escaped pair inside or around a block is text",
      templates: ["\\[[{{params.required}}]] [[a \\]] {{params.optional}}]]"],
      outsideOptionalBlocks: true,
      params: ["required"],
    },
    {
      title:
        "a run of backslashes is read once, so six are three and the pair after them is live",
      templates: ["\\\\\\\\\\\\{{params.live}}"],
      outsideOptionalBlocks: true,
      params: ["live"],
    },
    {
      title: "a block hides its placeholders only when asked to",
      templates: ["[[?key={{request.id}}&id={{params.id}}]]"],
      params: ["id"],
    },
  ])("$title", ({ templates, outsideOptionalBlocks, params }) => {
    expect(
      scanPlaceholders(templates, { outsideOptionalBlocks }),
    ).toMatchObject({ params });
  });
});
