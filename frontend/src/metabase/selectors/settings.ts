import { createSelector } from "@reduxjs/toolkit";

import { getUser } from "metabase/current-user";
import type { State } from "metabase/redux/store";
import { getPlan, getSetting } from "metabase/settings";
import type { TokenFeature, TokenStatus, Version } from "metabase-types/api";

export const isSsoEnabled = (state: State) =>
  getSetting(state, "ldap-enabled") ||
  getSetting(state, "google-auth-enabled") ||
  getSetting(state, "saml-enabled") ||
  getSetting(state, "other-sso-enabled?");

export type StorePaths =
  /** store main page */
  | ""
  /** checkout page */
  | "checkout"
  /** plans management page */
  | "account/manage/plans"
  /** development instance specific upsell */
  | "account/new-dev-instance"
  /** redirects to the specific instance storage management page */
  | "account/storage"
  /** EE, self-hosted upsell that communicates back with the instance */
  | "checkout/upgrade/self-hosted"
  /** upsell entry point, the store redirects to the www upgrade page */
  | "upgrade"
  /** transforms add-ons management page */
  | "account/transforms";

const DEFAULT_STORE_URL = "https://store.metabase.com/";

export function getStoreUrl(state: State, path: StorePaths = "") {
  try {
    const storeUrl = getSetting(state, "store-url");
    const url = new URL(path, storeUrl);
    return url.toString();
  } catch {
    return new URL(path, DEFAULT_STORE_URL).toString();
  }
}

// eslint-disable-next-line metabase/no-unconditional-metabase-links-render -- This is the implementation of getLearnUrl()
const LEARN_URL = "https://www.metabase.com/learn";

const getLearnUrlForPage = (page = "") =>
  page ? `${LEARN_URL}/${page}` : LEARN_URL;

export const CROWDIN_URL = "https://crowdin.com/project/metabase-i18n";

export type UtmProps = {
  utm_source?: string;
  utm_medium?: string;
  utm_campaign?: string;
  utm_content?: string;
};

type UrlWithUtmProps = { url: string } & UtmProps;

/** `url` with the given UTM parameters; `utm_source` defaults to `product`. */
const addUtmParams = (
  url: string,
  { utm_source = "product", utm_medium, utm_campaign, utm_content }: UtmProps,
) =>
  withSearchParams(url, { utm_source, utm_medium, utm_campaign, utm_content });

/** `url` with the given UTM parameters and the instance's plan as `source_plan`. */
export const getUrlWithUtm = createSelector(
  (state: State, props: UrlWithUtmProps) => props,
  (state: State) => getPlan(getSetting(state, "token-features")),
  ({ url, ...utm }: UrlWithUtmProps, plan: string) =>
    withSearchParams(addUtmParams(url, utm), { source_plan: plan }),
);

interface DocsUrlProps {
  page?: string;
  anchor?: string;
  /** Link to the latest docs instead of the running version's. */
  latest?: boolean;
  /** Says where in the product the link is; `utm_medium` defaults to `docs`. */
  utm?: UtmProps;
}

/** A link to a docs page, tagged with UTM parameters and the instance's plan. */
export const getDocsUrl = (state: State, props: DocsUrlProps) => {
  const url = getDocsUrlForVersion(
    props.latest ? undefined : getSetting(state, "version"),
    props.page,
    props.anchor,
  );

  return getUrlWithUtm(state, {
    ...props.utm,
    url,
    utm_medium: props.utm?.utm_medium ?? "docs",
  });
};

interface LearnUrlProps {
  /** Path under metabase.com/learn, optionally with an `#anchor`. */
  page?: string;
  /** Says where in the product the link is; `utm_medium` defaults to `learn`. */
  utm?: UtmProps;
}

/** A link to a Learn page, tagged with UTM parameters. */
export const getLearnUrl = ({ page, utm }: LearnUrlProps = {}) =>
  addUtmParams(getLearnUrlForPage(page), {
    ...utm,
    utm_medium: utm?.utm_medium ?? "learn",
  });

export const getDocsUrlForVersion = (
  version: Version | undefined,
  page = "",
  anchor = "",
) => {
  let tag = version?.tag;
  const matches = tag && tag.match(/v[01]\.(\d+)(?:\.\d+)?(-.*)?/);

  if (matches) {
    if (
      matches.length > 2 &&
      matches[2] &&
      "-snapshot" === matches[2].toLowerCase()
    ) {
      // always point -SNAPSHOT suffixes to "latest", since this is likely a development build off of master
      tag = "latest";
    } else {
      // otherwise, it's a regular OSS or EE version string, just link to the major OSS doc link
      tag = "v0." + matches[1];
    }
  } else {
    // otherwise, just link to the latest tag
    tag = "latest";
  }

  if (anchor) {
    anchor = `#${anchor}`;
  }

  // eslint-disable-next-line metabase/no-unconditional-metabase-links-render -- This function is only used by this file and "metabase/utils/settings"
  return `https://www.metabase.com/docs/${tag}/${page}${anchor}`;
};

export interface UpgradeUrlOpts {
  campaign: string;
  location: string;
  feature?: TokenFeature;
}

export type UrlModifier = (state: State, url: string) => string;

function withSearchParams(
  url: string,
  params: Record<string, string | null | undefined>,
) {
  const _url = new URL(url);
  Object.entries(params).forEach(([key, value]) => {
    if (value) {
      _url.searchParams.set(key, value);
    }
  });
  return _url.toString();
}

export const withUtmParams =
  ({ campaign, location }: Partial<UpgradeUrlOpts>): UrlModifier =>
  (state, url) => {
    const count = getSetting(state, "active-users-count");
    return withSearchParams(
      getUrlWithUtm(state, {
        url,
        utm_medium: "upsell",
        utm_campaign: campaign,
        utm_content: location,
      }),
      { utm_users: count != null ? String(count) : undefined },
    );
  };

export const withUserDetails: UrlModifier = (state, url) => {
  const user = getUser(state);
  const siteName = getSetting(state, "site-name");
  return withSearchParams(url, {
    email: user?.email,
    first_name: user?.first_name,
    last_name: user?.last_name,
    // eslint-disable-next-line metabase/no-literal-metabase-strings -- "Metabase" is the default site-name, not the admin's company
    company: siteName !== "Metabase" ? siteName : null,
  });
};

export const getUpgradeUrl = (
  state: State,
  { campaign, location, feature }: Partial<UpgradeUrlOpts> = {},
) => {
  const url = new URL(
    withUtmParams({ campaign, location })(state, getStoreUrl(state, "upgrade")),
  );
  if (feature) {
    url.searchParams.set("feature", feature);
  }

  const user = getUser(state);
  const isSuperuser = Boolean(user?.is_superuser);
  const isOss = getPlan(getSetting(state, "token-features")) === "oss";
  const isHosted = getSetting(state, "is-hosted?");
  const withPrefilledUserData = isSuperuser && isOss && !isHosted;
  return withPrefilledUserData
    ? withUserDetails(state, url.toString())
    : url.toString();
};

/**
 * ! The tokenStatus is only visible to admins
 */
export const getIsPaidPlan = createSelector(
  (state: State) => getSetting(state, "token-status"),
  (tokenStatus: TokenStatus | null) => {
    return tokenStatus != null && tokenStatus.valid;
  },
);

export const getTokenStatus = (state: State): TokenStatus | null =>
  getSetting(state, "token-status");
