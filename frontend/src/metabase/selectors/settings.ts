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

export const migrateToCloudGuideUrl = () =>
  // eslint-disable-next-line metabase/no-unconditional-metabase-links-render -- Only shown on Cloud during setup, before whitelabeling can be configured
  "https://www.metabase.com/docs/latest/cloud/migrate/guide";

export const getLearnUrl = (path = "") => {
  // eslint-disable-next-line metabase/no-unconditional-metabase-links-render -- This is the implementation of getLearnUrl()
  return `https://www.metabase.com/learn/${path}`;
};

export const CROWDIN_URL = "https://crowdin.com/project/metabase-i18n";

export type UtmProps = {
  utm_source?: string;
  utm_medium?: string;
  utm_campaign?: string;
  utm_content?: string;
};

type UrlWithUtmProps = { url: string } & UtmProps;

export const getUrlWithUtm = createSelector(
  (state: State, props: UrlWithUtmProps) => props,
  (state: State) => getPlan(getSetting(state, "token-features")),
  (props: UrlWithUtmProps, plan: string) => {
    const {
      utm_source = "product",
      utm_medium,
      utm_campaign,
      utm_content,
    } = props;

    const url = new URL(props.url);
    url.searchParams.set("utm_source", utm_source);
    if (utm_medium) {
      url.searchParams.set("utm_medium", utm_medium);
    }
    if (utm_campaign) {
      url.searchParams.set("utm_campaign", utm_campaign);
    }
    if (utm_content) {
      url.searchParams.set("utm_content", utm_content);
    }
    url.searchParams.set("source_plan", plan);

    return url.toString();
  },
);

interface DocsUrlProps {
  page?: string;
  anchor?: string;
  searchQuery?: string;
  /** Link to the latest docs instead of the running version's. */
  latest?: boolean;
  utm?: UtmProps;
}

export const getDocsUrl = (state: State, props: DocsUrlProps) => {
  const url = props.searchQuery
    ? `https://www.metabase.com/search?${new URLSearchParams({
        query: props.searchQuery,
      })}`
    : getDocsUrlForVersion(
        props.latest ? undefined : getSetting(state, "version"),
        props.page,
        props.anchor,
      );

  if (!props.utm) {
    return url;
  }

  return getUrlWithUtm(state, { url, ...props.utm });
};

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

  if (page) {
    page = `${page}.html`;
  }

  if (anchor) {
    anchor = `#${anchor}`;
  }

  // eslint-disable-next-line metabase/no-unconditional-metabase-links-render -- This function is only used by this file and "metabase/utils/settings"
  return `https://www.metabase.com/docs/${tag}/${page}${anchor}`;
};

interface UpsellUrlOpts {
  campaign?: string;
  location?: string;
}

export type UrlModifier = (state: State, url: string) => string;

export const withUtmParams =
  ({ campaign, location }: UpsellUrlOpts): UrlModifier =>
  (state, url) => {
    const _url = new URL(url);
    const count = getSetting(state, "active-users-count");
    Object.entries({
      utm_source: "product",
      utm_medium: "upsell",
      utm_campaign: campaign,
      utm_content: location,
      source_plan: getPlan(getSetting(state, "token-features")),
      utm_users: count != null ? String(count) : undefined,
    }).forEach(([key, value]) => {
      if (value) {
        _url.searchParams.set(key, value);
      }
    });
    return _url.toString();
  };

export const withUserDetails: UrlModifier = (state, url) => {
  const _url = new URL(url);
  const user = getUser(state);
  const siteName = getSetting(state, "site-name");
  Object.entries({
    email: user?.email,
    first_name: user?.first_name,
    last_name: user?.last_name,
    // eslint-disable-next-line metabase/no-literal-metabase-strings -- "Metabase" is the default site-name, not the admin's company
    company: siteName !== "Metabase" ? siteName : null,
  }).forEach(([key, value]) => {
    if (value) {
      _url.searchParams.set(key, value);
    }
  });
  return _url.toString();
};

export interface UpgradeUrlOpts {
  campaign?: string;
  location?: string;
  feature?: TokenFeature;
}

export const getUpgradeUrl = (
  state: State,
  { campaign, location, feature }: UpgradeUrlOpts = {},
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
