import { createMockActionProvider } from "metabase-types/api/mocks";

import {
  findKnownPlaceholder,
  getPlaceholderNames,
  getPlaceholderNamesOutsideOptionalBlocks,
  getPlaceholderOptions,
  getPlaceholderSuggestions,
  getProviderIconName,
  getUrlTemplateHost,
  getUrlWithoutScheme,
} from "./utils";

describe("getUrlTemplateHost", () => {
  it.each([
    ["https://crm.acme.com/discounts", "crm.acme.com"],
    ["https://crm.acme.com:8443/discounts", "crm.acme.com:8443"],
    ["https://crm.acme.com?id={{params.id}}", "crm.acme.com"],
    ["http://crm.acme.com#top", "crm.acme.com"],
    ["{{env.crm_url}}/deals/{{params.id}}", "{{env.crm_url}}"],
    ["https://{{env.crm_host}}/deals", "{{env.crm_host}}"],
    ["{{env.crm_url}}[[/{{params.id}}]]", "{{env.crm_url}}"],
    ["{{env.crm_url}}", "{{env.crm_url}}"],
  ])("finds the host of %s", (url, host) => {
    expect(getUrlTemplateHost(url)).toBe(host);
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

describe("getProviderIconName", () => {
  it("uses the provider's icon when the icon set has it", () => {
    expect(
      getProviderIconName(createMockActionProvider({ icon: "slack" })),
    ).toBe("slack");
  });

  it("falls back to a generic icon for one the icon set doesn't have", () => {
    expect(
      getProviderIconName(createMockActionProvider({ icon: "tracker" })),
    ).toBe("globe");
  });
});

describe("getPlaceholderNames", () => {
  it("finds each parameter, secret and env name once, in order", () => {
    expect(
      getPlaceholderNames([
        "{{env.crm_url}}/deals/{{params.deal_id}}[[?note={{ params.note }}]]",
        "Bearer {{secrets.crm_token}}",
        "{{params.deal_id}} by {{user.email}} as {{request.id}}",
      ]),
    ).toEqual({
      params: ["deal_id", "note"],
      secrets: ["crm_token"],
      env: ["crm_url"],
    });
  });

  it("ignores a placeholder that isn't closed", () => {
    expect(getPlaceholderNames(["{{params.deal_id"])).toEqual({
      params: [],
      secrets: [],
      env: [],
    });
  });

  it("reads an odd run of backslashes before a pair as making it text, and two backslashes as one", () => {
    expect(
      getPlaceholderNames([
        "\\{{params.escaped}} \\\\{{params.after_backslash}}",
        "\\\\\\{{params.escaped_after_backslash}} \\{{{params.braces}}",
        "{{params.closed\\}}",
      ]).params,
    ).toEqual(["after_backslash"]);
  });
});

describe("getPlaceholderNamesOutsideOptionalBlocks", () => {
  it("reads an escaped pair inside or around a block as text", () => {
    expect(
      getPlaceholderNamesOutsideOptionalBlocks([
        "\\[[{{params.required}}]] [[a \\]] {{params.optional}}]]",
      ]).params,
    ).toEqual(["required"]);
  });

  it("reads a run of backslashes once, so six are three and the pair after them is live", () => {
    expect(
      getPlaceholderNamesOutsideOptionalBlocks(["\\\\\\\\\\\\{{params.live}}"])
        .params,
    ).toEqual(["live"]);
  });
});

describe("findKnownPlaceholder", () => {
  // the table of `graphql-query-placeholder-test` in metabase.http-request.render-test, which tests the backend's
  // copy of the pattern
  const GRAPHQL_QUERY =
    "query Issues($team: String!, $first: Int, $labels: [[String!]!]) {\n" +
    "  # don't read \\{{ as an escape\n" +
    '  issues(team: $team, first: $first, labels: $labels) {nodes {title note(default: "{{ draft")}}}';

  it.each<[string, boolean]>([
    ["{{params.x}}", true],
    ["{{ params.x }}", true],
    ["{{user.email}}", true],
    ["{{env.base}}", true],
    ["{{secrets.token}}", true],
    ["{{request.id}}", true],
    ["{{app.slug}}", true],
    ["{{action.entity_id}}", true],
    ["{{config.team}}", true],
    ["{{{params.x}}}", true],
    ["\\{{params.x}}", true],
    ["[[{{params.x}}]]", true],
    ['{ a(b: "{{params.x}}") }', true],
    ["{{params.x", false],
    ["{{x}}", false],
    ["{{params}}", false],
    ["{{Params.x}}", false],
    ["{{paramsx.y}}", false],
    ["{{foo.x}}", false],
    ['{{"a": 1}}', false],
    ["{params.x}", false],
    ["$params.x", false],
    ["{ a(labels: [[String!]!]) }}}", false],
    [GRAPHQL_QUERY, false],
  ])("finds a known placeholder in %j: %s", (query, isFound) => {
    expect(findKnownPlaceholder(query) !== undefined).toBe(isFound);
  });

  it("gives the placeholder it finds", () => {
    expect(findKnownPlaceholder('{ a(b: "{{ params.x }}") }')).toBe(
      "{{ params.x }}",
    );
  });
});

describe("getPlaceholderSuggestions", () => {
  const options = getPlaceholderOptions({
    params: ["deal_id"],
    secrets: ["crm_token"],
    env: ["crm_url"],
  });

  it("offers every placeholder after {{", () => {
    expect(getPlaceholderSuggestions("Bearer {{", options)).toEqual({
      from: 7,
      options: [
        "params.deal_id",
        "env.crm_url",
        "secrets.crm_token",
        "user.id",
        "user.email",
        "user.first_name",
        "user.last_name",
        "user.groups",
        "request.id",
      ],
    });
  });

  it.each([
    ["{{params.", ["params.deal_id"]],
    ["{{ env.", ["env.crm_url"]],
    ["{{secrets.c", ["secrets.crm_token"]],
    ["{{user.f", ["user.first_name"]],
    ["{{req", ["request.id"]],
  ])("offers the placeholders that complete %s", (text, expected) => {
    expect(getPlaceholderSuggestions(text, options)?.options).toEqual(expected);
  });

  it("offers nothing outside a placeholder", () => {
    expect(getPlaceholderSuggestions("https://crm/", options)).toBeNull();
    expect(
      getPlaceholderSuggestions("{{params.deal_id}}/", options),
    ).toBeNull();
  });
});
