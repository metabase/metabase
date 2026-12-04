import { createMockActionProvider } from "metabase-types/api/mocks";

import {
  getPlaceholderNames,
  getPlaceholderNamesOutsideOptionalBlocks,
  getPlaceholderOptions,
  getPlaceholderSuggestions,
  getProviderIconName,
  getUrlTemplateHost,
  getUrlWithoutScheme,
  graphqlWrites,
  hasRequestPlaceholder,
} from "./utils";

// the query of `graphql-query` in metabase.http-request.render-test
const GRAPHQL_QUERY =
  "query Issues($team: String!, $first: Int, $labels: [[String!]!]) {\n" +
  "  # don't read \\{{ as an escape\n" +
  '  issues(team: $team, first: $first, labels: $labels) {nodes {title note(default: "{{ draft")}}}';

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

describe("hasRequestPlaceholder", () => {
  it("finds {{request.id}} anywhere, an optional block included, but not escaped", () => {
    expect(hasRequestPlaceholder(["https://x.test", "{{ request.id }}"])).toBe(
      true,
    );
    expect(hasRequestPlaceholder(["[[?key={{request.id}}]]"])).toBe(true);
    expect(hasRequestPlaceholder(["\\{{request.id}}", "{{params.id}}"])).toBe(
      false,
    );
  });
});

describe("graphqlWrites", () => {
  // the table of `graphql-writes-cases` in metabase.http-request.render-test, which tests the backend's copy of it
  it.each<[string, boolean]>([
    // an operation that writes, wherever it comes
    ["mutation M { a }", true],
    ["# reads\n  mutation { a }", true],
    ["fragment F on Issue { id } mutation { issueCreate { ...F } }", true],
    ["query Q { a } mutation W { b }", true],
    ["subscription { s }", true],
    ["mutation", true],
    ["query Q { a },mutation { b }", true],
    ["query Q { a }\r# x\rmutation { b }", true],
    ['query Q { a(b: "\\"") } mutation { b }', true],
    ['query Q { a(b: """x \\""" y""") } mutation { b }', true],
    // the false positive: a definition, variable or type named exactly that
    ["query Q($mutation: Int) { a }", true],
    // reads: the word below depth 0, in a string or a comment, or part of a longer name, or in another case
    ['query Q { issue(note: "mutation") { id } }', false],
    ["{ mutationLog { id } }", false],
    ['query Q { issue(note: """mutation""") { id } }', false],
    ["query Q { a } # mutation", false],
    ["{ a }", false],
    ["query mutationLog { a }", false],
    ["query Mutation { a }", false],
    ["query Q { a } fragment mutationFields on M { b }", false],
    ['query Q($n: String = "mutation") { a }', false],
    ['query Q($n: String = """mutation""") { a }', false],
    ['query Q($n: String = "a \\" mutation") { a }', false],
    ['query Q($n: String = """a \\""" mutation""") { a }', false],
    // a brace in a string or a comment doesn't close the operation
    ['{ a(b: "}") mutation }', false],
    ["{ a # }\n mutation }", false],
    [GRAPHQL_QUERY, false],
  ])("says whether %j writes: %s", (query, writes) => {
    expect(graphqlWrites(query)).toBe(writes);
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
