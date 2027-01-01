import { createSelector } from "@reduxjs/toolkit";

import type { SdkStoreState } from "embedding-sdk-bundle/store/types";
import { EMBEDDING_SDK_CONFIG } from "metabase/embedding-sdk/config";
import type { State } from "metabase/redux/store";
import { getSetting, getTokenFeature } from "metabase/settings";
import { deriveFullMetabaseTheme } from "metabase/ui/colors";
import { WHITELABEL_ACCENT_KEYS } from "metabase/ui/colors/constants/whitelabel-colors";

export const getIsGuestEmbedRaw = (state: SdkStoreState) =>
  state.sdk?.isGuestEmbed;

export const getIsGuestEmbed = (state: SdkStoreState) =>
  Boolean(state.sdk?.isGuestEmbed);

export const getInitStatus = (state: SdkStoreState) => state.sdk?.initStatus;

export const getLoginStatus = (state: SdkStoreState) => state.sdk?.initStatus;

export const getIsLoggedIn = (state: SdkStoreState) =>
  getLoginStatus(state).status === "success";

export const getSessionTokenState = (state: SdkStoreState) => state.sdk.token;

export const getGuestTokenForMount = (state: SdkStoreState, mountId: string) =>
  state.sdk.token.guestTokensByMount[mountId] ?? null;

export const getPlugins = (state: SdkStoreState) => state.sdk.plugins;

export const getEventHandlers = (state: SdkStoreState | State) =>
  "sdk" in state ? state.sdk.eventHandlers : null;

export const getUsageProblem = (state: SdkStoreState) => state.sdk.usageProblem;

export const getErrorComponent = (state: SdkStoreState) =>
  state.sdk.errorComponent;

export const getError = (state: SdkStoreState) => state.sdk.error;

export const getMetabaseInstanceUrl = (state: SdkStoreState) =>
  state.sdk?.metabaseInstanceUrl;

export const getMetabaseInstanceVersion = (state: SdkStoreState) =>
  state.sdk?.metabaseInstanceVersion ?? getSetting(state, "version")?.tag;

export const getFetchRefreshTokenFn = (state: SdkStoreState) =>
  state.sdk.fetchRefreshTokenFn;

export const getPluginsReady = (state: SdkStoreState) => state.sdk.pluginsReady;

export const getAvailableFonts = (state: SdkStoreState) =>
  getSetting(state, "available-fonts");

/** The colors an admin chose for the instance. A color left out is Metabase's own. */
export type ApplicationColors = {
  brand?: string;

  /** All eight chart colors in order, once an admin has set any of them. */
  charts?: string[];
};

// Memoized: `useLazySelector` needs the same object back for the same state.
export const getApplicationColors = createSelector(
  (state: SdkStoreState) => getSetting(state, "application-colors"),
  (settings): ApplicationColors | null => {
    // The settings haven't loaded yet.
    if (!settings) {
      return null;
    }

    const { brand, filter, summarize, ...chartColors } = settings;

    if (Object.keys(chartColors).length === 0) {
      return { brand };
    }

    const { colors } = deriveFullMetabaseTheme({
      colorScheme: "light",
      whitelabelColors: settings,
    });

    return { brand, charts: WHITELABEL_ACCENT_KEYS.map((key) => colors[key]) };
  },
);

export const getHasTokenFeature = (state: SdkStoreState) => {
  // When the setting haven't been loaded or failed to query, we assume that the
  // feature is _enabled_ first.
  if (!getSetting(state, "token-features")) {
    return true;
  }

  return getTokenFeature(state, EMBEDDING_SDK_CONFIG.tokenFeatureKey);
};
