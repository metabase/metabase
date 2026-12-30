import { createMockSettingsState, createMockState } from "__support__/state";
import {
  createMockTokenFeatures,
  createMockTokenStatus,
  createMockUser,
} from "metabase-types/api/mocks";

import {
  getDocsUrl,
  getIsPaidPlan,
  getLearnUrl,
  getStoreUrl,
  getUpgradeUrl,
  withUserDetails,
  withUtmParams,
} from "./settings";

describe("getUpgradeUrl user details", () => {
  const setup = ({
    isAdmin = true,
    isHosted = false,
    features = {},
    siteName = "Acme & Co",
    storeUrl,
  }: {
    isAdmin?: boolean;
    isHosted?: boolean;
    features?: Parameters<typeof createMockTokenFeatures>[0];
    siteName?: string;
    storeUrl?: string;
  } = {}) =>
    createMockState({
      currentUser: createMockUser({
        email: "jane+test@example.com",
        first_name: "Jane",
        last_name: "Doe Smith",
        is_superuser: isAdmin,
      }),
      settings: createMockSettingsState({
        "token-features": createMockTokenFeatures(features),
        "is-hosted?": isHosted,
        "site-name": siteName,
        ...(storeUrl && { "store-url": storeUrl }),
      }),
    });

  it.each([
    { siteName: "Acme & Co", company: { company: "Acme & Co" } },
    { siteName: "Metabase", company: {} },
  ])(
    "sends OSS admins' details to the store (site name $siteName)",
    ({ siteName, company }) => {
      const url = new URL(
        getUpgradeUrl(setup({ siteName }), {
          campaign: "sso",
          location: "license",
        }),
      );
      expect(url.origin + url.pathname).toBe(
        "https://store.staging.metabase.com/upgrade",
      );
      expect(Object.fromEntries(url.searchParams)).toEqual({
        utm_source: "product",
        utm_medium: "upsell",
        utm_campaign: "sso",
        utm_content: "license",
        source_plan: "oss",
        email: "jane+test@example.com",
        first_name: "Jane",
        last_name: "Doe Smith",
        ...company,
      });
    },
  );

  it.each([
    { name: "for non-admins", state: () => setup({ isAdmin: false }) },
    {
      name: "on paid plans",
      state: () => setup({ features: { hosting: true } }),
    },
    { name: "on hosted instances", state: () => setup({ isHosted: true }) },
  ])("sends no user details $name", ({ state }) => {
    const url = new URL(getUpgradeUrl(state(), { location: "license" }));
    expect(url.pathname).toBe("/upgrade");
    expect(url.searchParams.has("email")).toBe(false);
  });

  it("uses the default store when the store URL is invalid", () => {
    const url = new URL(
      getUpgradeUrl(setup({ storeUrl: "false" }), { location: "license" }),
    );
    expect(url.origin + url.pathname).toBe(
      "https://store.metabase.com/upgrade",
    );
  });
});

describe("withUtmParams", () => {
  it("adds upsell params to any URL, keeping its own", () => {
    const state = createMockState({
      settings: createMockSettingsState({
        "token-features": createMockTokenFeatures({ hosting: true }),
        "active-users-count": 5,
      }),
    });

    expect(
      withUtmParams({ campaign: "storage", location: "settings" })(
        state,
        "https://store.metabase.com/account/storage?foo=bar",
      ),
    ).toBe(
      "https://store.metabase.com/account/storage?foo=bar&utm_source=product&utm_medium=upsell&utm_campaign=storage&utm_content=settings&source_plan=starter&utm_users=5",
    );
  });

  it.each([
    { features: { hosting: true, sso_jwt: true }, plan: "pro-cloud" },
    { features: { hosting: false, sso_jwt: true }, plan: "pro-self-hosted" },
  ])("sets source_plan to $plan on that paid plan", ({ features, plan }) => {
    const state = createMockState({
      settings: createMockSettingsState({
        "token-features": createMockTokenFeatures(features),
      }),
    });

    const url = new URL(
      withUtmParams({ campaign: "storage", location: "settings" })(
        state,
        "https://www.metabase.com",
      ),
    );
    expect(url.searchParams.get("source_plan")).toBe(plan);
  });
});

describe("withUserDetails", () => {
  const setup = ({
    siteName,
    hasUser = true,
  }: {
    siteName: string;
    hasUser?: boolean;
  }) =>
    createMockState({
      currentUser: hasUser
        ? createMockUser({
            email: "jane+test@example.com",
            first_name: "Jane",
            last_name: null,
          })
        : null,
      settings: createMockSettingsState({ "site-name": siteName }),
    });

  it.each([
    { siteName: "Acme & Co", company: { company: "Acme & Co" } },
    { siteName: "Metabase", company: {} },
    { siteName: "", company: {} },
  ])(
    "adds the user's details to any URL, keeping its own (site name '$siteName')",
    ({ siteName, company }) => {
      const url = new URL(
        withUserDetails(
          setup({ siteName }),
          "https://store.metabase.com/checkout?foo=bar",
        ),
      );
      expect(Object.fromEntries(url.searchParams)).toEqual({
        foo: "bar",
        email: "jane+test@example.com",
        first_name: "Jane",
        ...company,
      });
    },
  );

  it("adds only the company when there is no current user", () => {
    const url = new URL(
      withUserDetails(
        setup({ siteName: "Acme & Co", hasUser: false }),
        "https://store.metabase.com/checkout?foo=bar",
      ),
    );
    expect(Object.fromEntries(url.searchParams)).toEqual({
      foo: "bar",
      company: "Acme & Co",
    });
  });
});

describe("getIsPaidPlan", () => {
  it("should return false if there is no token", () => {
    const state = createMockState({
      settings: createMockSettingsState({
        "token-status": null,
      }),
    });

    expect(getIsPaidPlan(state)).toEqual(false);
  });

  it("should return false if there is an invalid token", () => {
    const state = createMockState({
      settings: createMockSettingsState({
        "token-status": createMockTokenStatus({ valid: false }),
      }),
    });

    expect(getIsPaidPlan(state)).toEqual(false);
  });

  it("should return true if there is a valid token", () => {
    const state = createMockState({
      settings: createMockSettingsState({
        "token-status": createMockTokenStatus({ valid: true }),
      }),
    });

    expect(getIsPaidPlan(state)).toEqual(true);
  });
});

// function withTempSetting(settingName, settingValue, thunk) {
//   const origVal = MetabaseSettings.get(settingName);
//   MetabaseSettings.set(settingName, settingValue);
//   try {
//     thunk();
//   } finally {
//     MetabaseSettings.set(settingName, origVal);
//   }
// }

const getUrlWithoutQuery = (url: string) => {
  const { origin, pathname, hash } = new URL(url);
  return `${origin}${pathname}${hash}`;
};

describe("getDocsUrl", () => {
  // all of these should point to the same doc URL
  [
    ["v0.41.0", "v0.41"],
    [undefined, "latest"],
    ["v0.41.1-SNAPSHOT", "latest"],
    ["v0.41.2-rc1", "v0.41"],
    ["v0.41.3-RC2", "v0.41"],
    ["v1.41.4", "v0.41"],
    ["v1.41.3-snapshot", "latest"],
    ["v1.41.2-rc1", "v0.41"],
    ["v1.41.1-RANDOM-SUFFIX", "v0.41"],
  ].forEach((v) => {
    it("handles version " + v[0] + " by pointing it to " + v[1], () => {
      const state = createMockState({
        settings: createMockSettingsState({
          version: { tag: v[0] },
        }),
      });

      expect(getUrlWithoutQuery(getDocsUrl(state, { page: "foo/bar" }))).toBe(
        "https://www.metabase.com/docs/" + v[1] + "/foo/bar",
      );
    });
  });

  it("handles anchor", () => {
    const state = createMockState({
      settings: createMockSettingsState({
        version: { tag: "v0.41.0" },
      }),
    });

    expect(
      getUrlWithoutQuery(getDocsUrl(state, { page: "foo/bar", anchor: "baz" })),
    ).toBe("https://www.metabase.com/docs/v0.41/foo/bar#baz");
  });

  it("links to the latest docs when asked, whatever the running version", () => {
    const state = createMockState({
      settings: createMockSettingsState({
        version: { tag: "v0.41.0" },
      }),
    });

    expect(
      getUrlWithoutQuery(getDocsUrl(state, { page: "foo/bar", latest: true })),
    ).toBe("https://www.metabase.com/docs/latest/foo/bar");
  });

  it("tags every link as coming from the product's docs links", () => {
    const state = createMockState({
      settings: createMockSettingsState({
        version: { tag: "v0.41.0" },
      }),
    });

    const url = new URL(getDocsUrl(state, { page: "foo/bar", anchor: "baz" }));

    expect(Object.fromEntries(url.searchParams)).toEqual({
      utm_source: "product",
      utm_medium: "docs",
      source_plan: "oss",
    });
    expect(url.hash).toBe("#baz");
  });

  it("adds the campaign and content of the link's location", () => {
    const state = createMockState({
      settings: createMockSettingsState({
        version: { tag: "v0.41.0" },
      }),
    });

    const url = new URL(
      getDocsUrl(state, {
        page: "foo/bar",
        utm: { utm_campaign: "permissions", utm_content: "data_permissions" },
      }),
    );

    expect(Object.fromEntries(url.searchParams)).toEqual({
      utm_source: "product",
      utm_medium: "docs",
      utm_campaign: "permissions",
      utm_content: "data_permissions",
      source_plan: "oss",
    });
  });

  it("adds the instance's plan", () => {
    const state = createMockState({
      settings: createMockSettingsState({
        "token-features": createMockTokenFeatures({
          advanced_permissions: true,
        }),
      }),
    });

    const url = new URL(getDocsUrl(state, { page: "foo/bar" }));

    expect(url.searchParams.get("source_plan")).toBe("pro-self-hosted");
  });
});

describe("getLearnUrl", () => {
  it("links to the Learn home page without a trailing slash", () => {
    expect(getUrlWithoutQuery(getLearnUrl())).toBe(
      "https://www.metabase.com/learn",
    );
  });

  it("links to a Learn page and keeps its anchor after the UTM parameters", () => {
    const url = getLearnUrl({
      page: "foo/bar#baz",
      utm: { utm_campaign: "models", utm_content: "new_model_options" },
    });

    expect(getUrlWithoutQuery(url)).toBe(
      "https://www.metabase.com/learn/foo/bar#baz",
    );
    expect(Object.fromEntries(new URL(url).searchParams)).toEqual({
      utm_source: "product",
      utm_medium: "learn",
      utm_campaign: "models",
      utm_content: "new_model_options",
    });
  });
});

describe("getStoreUrlFromState", () => {
  it("should return the correct URL", () => {
    const state = createMockState({
      settings: createMockSettingsState({
        "store-url": "https://test-store.metabase.com",
      }),
    });

    expect(getStoreUrl(state)).toBe("https://test-store.metabase.com/");

    expect(getStoreUrl(state, "account/manage/plans")).toBe(
      "https://test-store.metabase.com/account/manage/plans",
    );
  });

  it("should return for falsey values", () => {
    const stateUndefined = createMockState({
      settings: createMockSettingsState({
        "store-url": undefined,
      }),
    });

    const stateCorruptedString = createMockState({
      settings: createMockSettingsState({
        "store-url": "false",
      }),
    });

    expect(getStoreUrl(stateUndefined)).toBe("https://store.metabase.com/");
    expect(getStoreUrl(stateCorruptedString)).toBe(
      "https://store.metabase.com/",
    );
    expect(getStoreUrl(stateCorruptedString, "account/storage")).toBe(
      "https://store.metabase.com/account/storage",
    );
  });
});
