import { createMockSettingsState, createMockState } from "__support__/state";
import {
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { type UpgradeUrlOpts, getUpgradeUrl } from "./settings";
import { cases } from "./upgrade-url-cases.json";

const FEATURES_BY_PLAN: Record<
  string,
  { hosting?: boolean; sso_jwt?: boolean }
> = {
  oss: {},
  starter: { hosting: true },
  "pro-cloud": { hosting: true, sso_jwt: true },
  "pro-self-hosted": { sso_jwt: true },
};

type Instance = (typeof cases)[number]["instance"] & {
  user?: { email: string; first_name: string; last_name: string };
  site_name?: string;
};

const createState = ({
  plan,
  users,
  admin,
  hosted,
  user,
  site_name,
}: Instance) =>
  createMockState({
    currentUser: createMockUser({ ...user, is_superuser: admin }),
    settings: createMockSettingsState({
      "token-features": createMockTokenFeatures(FEATURES_BY_PLAN[plan]),
      "active-users-count": users,
      "is-hosted?": hosted,
      // admin-only setting
      "store-url": admin ? "https://store.metabase.com" : undefined,
      ...(site_name && { "site-name": site_name }),
    }),
  });

describe("getUpgradeUrl cases shared with the store", () => {
  it.each(cases)("$name", ({ instance, opts, query }) => {
    // JSON imports widen `feature` to string; the fixture holds token feature keys
    const upgradeUrlOpts = opts as Partial<UpgradeUrlOpts>;
    expect(getUpgradeUrl(createState(instance), upgradeUrlOpts)).toBe(
      `https://store.metabase.com/upgrade?${query}`,
    );
  });
});
