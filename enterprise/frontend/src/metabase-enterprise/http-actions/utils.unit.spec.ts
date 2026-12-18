import { MOCK_HTTP_SERVICE_ENTITY_ID } from "metabase-types/api/mocks";

import { getParameterItems, scanPlaceholders } from "./utils";

describe("getParameterItems", () => {
  it("lists the parameters, marking those no placeholder uses", () => {
    expect(
      getParameterItems({
        service: MOCK_HTTP_SERVICE_ENTITY_ID,
        parameters: [
          { slug: "legacy", type: "string" },
          { slug: "deal_id", type: "integer", required: true },
          { slug: "note", type: "string" },
          { slug: "key", type: "string" },
          { slug: "value", type: "string" },
        ],
        request: {
          method: "POST",
          path: "/deals/{{params.deal_id}}[[?note={{params.note}}]]",
          body: {
            type: "json",
            content: { "{{params.key}}": ["{{params.value}}"] },
          },
        },
      }).map(({ parameter, isUsed }) => [parameter.slug, isUsed]),
    ).toEqual([
      ["legacy", false],
      ["deal_id", true],
      ["note", true],
      ["key", false],
      ["value", true],
    ]);
  });

  it("doesn't count an escaped placeholder or one in a GraphQL query as a use", () => {
    expect(
      getParameterItems({
        service: MOCK_HTTP_SERVICE_ENTITY_ID,
        parameters: [
          { slug: "id", type: "string" },
          { slug: "escaped", type: "string" },
          { slug: "in_query", type: "string" },
          { slug: "as_text", type: "string" },
        ],
        request: {
          method: "POST",
          path: "/graphql/\\{{params.escaped}}",
          body: {
            type: "graphql",
            query: 'query { issue(id: "{{params.in_query}}") { title } }',
            variables: { id: "{{params.id}}", note: "\\{{params.as_text}}" },
          },
        },
      }).map(({ parameter, isUsed }) => [parameter.slug, isUsed]),
    ).toEqual([
      ["id", true],
      ["escaped", false],
      ["in_query", false],
      ["as_text", false],
    ]);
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
      title:
        "a run of backslashes is read once, so six are three and the pair after them is live",
      templates: ["\\\\\\\\\\\\{{params.live}}"],
      params: ["live"],
    },
  ])("$title", ({ templates, params }) => {
    expect(scanPlaceholders(templates)).toMatchObject({ params });
  });
});
