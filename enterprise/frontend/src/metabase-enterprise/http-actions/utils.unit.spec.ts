import { createMockActionProvider } from "metabase-types/api/mocks";

import {
  getPlaceholderOptions,
  getPlaceholderSuggestions,
  getProviderIconName,
  getUrlTemplateHost,
  getUrlWithoutScheme,
  scanPlaceholders,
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

describe("scanPlaceholders", () => {
  it("finds each parameter, secret and env name once, in order, and the request", () => {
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
      request: true,
    });
  });

  it("ignores a placeholder that isn't closed", () => {
    expect(scanPlaceholders(["{{params.deal_id"])).toEqual({
      params: [],
      secrets: [],
      env: [],
      request: false,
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
      request: false,
    },
    {
      title: "an escaped pair inside or around a block is text",
      templates: ["\\[[{{params.required}}]] [[a \\]] {{params.optional}}]]"],
      outsideOptionalBlocks: true,
      params: ["required"],
      request: false,
    },
    {
      title:
        "a run of backslashes is read once, so six are three and the pair after them is live",
      templates: ["\\\\\\\\\\\\{{params.live}}"],
      outsideOptionalBlocks: true,
      params: ["live"],
      request: false,
    },
    {
      title: "a block hides its placeholders only when asked to",
      templates: ["[[?key={{request.id}}&id={{params.id}}]]"],
      params: ["id"],
      request: true,
    },
  ])("$title", ({ templates, outsideOptionalBlocks, params, request }) => {
    expect(
      scanPlaceholders(templates, { outsideOptionalBlocks }),
    ).toMatchObject({ params, request });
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
