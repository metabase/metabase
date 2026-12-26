/* eslint-disable @typescript-eslint/no-unsafe-argument, @typescript-eslint/no-unsafe-assignment, @typescript-eslint/no-unsafe-member-access, @typescript-eslint/no-unsafe-return -- FIXME: any-typed values */
/**
 * Early auth initialization that runs in the bootstrap chunk.
 *
 * This starts authentication as soon as the auth config is available,
 * in parallel with loading the main bundle chunks.
 *
 * Uses shared auth functions from embedding/auth-common for SSO discovery,
 * JWT exchange, and session validation. Rspack inlines these into the bootstrap
 * bundle since the bootstrap entry is excluded from splitChunks.
 */

import type { MetabaseProviderPropsStoreExternalProps } from "embedding-sdk-bundle/components/public/ComponentProvider";
import * as MetabaseError from "embedding-sdk-shared/errors";
import type { MetabaseProviderPropsStore } from "embedding-sdk-shared/lib/ensure-metabase-provider-props-store";
import {
  type RecordSdkInitMark,
  type SdkInitMarks,
  withSdkTimingMarks,
} from "embedding-sdk-shared/lib/with-sdk-timing-marks";
import type { SdkAuthState } from "embedding-sdk-shared/types/auth-state";
import {
  connectToInstanceAuthSso,
  jwtDefaultRefreshTokenFunction,
  validateSession,
} from "embedding/auth-common";

const SDK_AUTH_STATE_KEY = "METABASE_EMBEDDING_SDK_AUTH_STATE";

function getWindow() {
  return typeof window !== "undefined" ? window : null;
}

function setAuthState(state: SdkAuthState): void {
  const win = getWindow();
  if (win) {
    win[SDK_AUTH_STATE_KEY] = state;
  }
}

function getAuthState(): SdkAuthState | undefined {
  return getWindow()?.[SDK_AUTH_STATE_KEY];
}

/**
 * Wait for the auth config to be available in the provider props store,
 * then start auth immediately.
 */
function waitForAuthConfigAndStartEarlyAuthFlow() {
  const win = getWindow();
  if (!win) {
    return;
  }

  // Check if auth already started (shouldn't happen, but defensive)
  if (getAuthState()?.status) {
    return;
  }

  // Subscribe to store changes
  const checkForAuthConfigAndStartJwtAuth = () => {
    // The window global stores its props untyped; the bundle pins the type.
    const store = win.METABASE_PROVIDER_PROPS_STORE as
      | MetabaseProviderPropsStore<MetabaseProviderPropsStoreExternalProps>
      | undefined;

    if (!store) {
      return false;
    }

    const state = store.getState();
    const authConfig = state?.props?.authConfig;

    if (authConfig) {
      startJwtAuth(authConfig);
      return true;
    }
    return false;
  };

  // Check immediately
  if (checkForAuthConfigAndStartJwtAuth()) {
    return;
  }

  // Poll for store for a second. If the provider hasn't mounted by then we'll just do normal auth
  let attempts = 0;
  const maxAttempts = 100;
  const delay = 10;
  const checkInterval = () => {
    if (attempts >= maxAttempts) {
      setAuthState({ status: "skipped" });
      return;
    }

    attempts++;

    setTimeout(() => {
      if (!checkForAuthConfigAndStartJwtAuth()) {
        checkInterval();
      }
    }, delay);
  };

  checkInterval();
}

function startJwtAuth(authConfig: any) {
  // Bail out: guest embeds, API key auth or SAML — these can't done in parallel
  if (
    authConfig.isGuest ||
    ("apiKey" in authConfig && authConfig.apiKey) ||
    authConfig.preferredAuthMethod === "saml"
  ) {
    setAuthState({ status: "skipped" });
    return;
  }

  const startedAtMs = performance.now();
  const initMarks: SdkInitMarks = {};
  const inProgressState: SdkAuthState = { status: "in-progress", startedAtMs };
  setAuthState(inProgressState);

  performFullAuthFlow({
    metabaseInstanceUrl: authConfig.metabaseInstanceUrl,
    jwtProviderUri:
      "jwtProviderUri" in authConfig ? authConfig.jwtProviderUri : undefined,
    preferredAuthMethod:
      "preferredAuthMethod" in authConfig
        ? authConfig.preferredAuthMethod
        : undefined,
    fetchRequestToken:
      "fetchRequestToken" in authConfig
        ? authConfig.fetchRequestToken
        : undefined,
    recordMark: (mark, timeMs) => {
      initMarks[mark] = timeMs;
    },
  })
    .then((result) => {
      // This state was cleared or replaced while we waited, so the result is stale
      if (getAuthState() !== inProgressState) {
        return;
      }
      if (result === null) {
        // Non-JWT auth method (e.g. SAML) — fall back to normal auth
        setAuthState({ status: "skipped" });
        return;
      }
      setAuthState({
        status: "completed",
        session: result.session,
        user: result.user,
        siteSettings: result.siteSettings,
        startedAtMs,
        completedAtMs: performance.now(),
        initMarks,
        isJwtProviderUriPassed: Boolean(
          "jwtProviderUri" in authConfig && authConfig.jwtProviderUri,
        ),
      });
    })
    .catch((error) => {
      console.error("SDK Bootstrap Auth: Auth failed:", error);
      if (getAuthState() !== inProgressState) {
        return;
      }
      setAuthState({ status: "error", error, startedAtMs });
    });
}

async function performFullAuthFlow(config: {
  metabaseInstanceUrl: string;
  jwtProviderUri?: string;
  preferredAuthMethod?: string;
  fetchRequestToken?: () => Promise<{ jwt: string }>;
  recordMark: RecordSdkInitMark;
}): Promise<{
  session: any;
  user: any;
  siteSettings: SdkAuthState["siteSettings"];
} | null> {
  const headers = getSdkRequestHeaders();

  // Step 1: SSO discovery (skip if jwtProviderUri provided)
  const ssoResult = config.jwtProviderUri
    ? { method: "jwt" as const, url: config.jwtProviderUri }
    : await withSdkTimingMarks(config.recordMark, "sso_discovery", () =>
        connectToInstanceAuthSso(config.metabaseInstanceUrl, {
          headers,
          // Unjustified type cast. FIXME
          preferredAuthMethod: config.preferredAuthMethod as
            | "jwt"
            | "saml"
            | undefined,
        }),
      );

  if (ssoResult.method !== "jwt") {
    // SAML (or any non-JWT method) requires a popup — can't be pre-fetched
    return null;
  }

  // Steps 2+3: Fetch JWT from customer backend + exchange for session token
  const session = await jwtDefaultRefreshTokenFunction(
    ssoResult.url,
    config.metabaseInstanceUrl,
    getSdkRequestHeaders(ssoResult.hash),
    config.fetchRequestToken ?? null,
    config.recordMark,
  );

  validateSession(session);

  // Step 4: Fetch user and site settings in parallel (bootstrap-specific)
  const authHeaders = {
    ...headers,
    // eslint-disable-next-line metabase/no-literal-metabase-strings -- header name
    "X-Metabase-Session": session.id,
  };

  const [user, siteSettings] = await Promise.all([
    withSdkTimingMarks(config.recordMark, "current_user", () =>
      fetch(`${config.metabaseInstanceUrl}/api/user/current`, {
        headers: authHeaders,
      }).then(async (r) => {
        if (!r.ok) {
          throw MetabaseError.USER_FETCH_FAILED();
        }
        return r.json();
      }),
    ),
    withSdkTimingMarks(config.recordMark, "session_properties", () =>
      fetch(`${config.metabaseInstanceUrl}/api/session/properties`, {
        headers: authHeaders,
      }).then(async (r) => {
        if (!r.ok) {
          throw new Error(`Failed to fetch session properties: ${r.status}`);
        }
        return r.json();
      }),
    ),
  ]);

  return { session, user, siteSettings };
}

function getSdkRequestHeaders(hash?: string): Record<string, string> {
  return {
    // eslint-disable-next-line metabase/no-literal-metabase-strings -- header name
    "X-Metabase-Client": "embedding-sdk-react",
    // eslint-disable-next-line metabase/no-literal-metabase-strings -- header name
    "X-Metabase-Client-Version":
      getWindow()?.METABASE_EMBEDDING_SDK_PACKAGE_BUILD_INFO?.version ??
      "unknown",
    // eslint-disable-next-line metabase/no-literal-metabase-strings -- header name
    ...(hash && { "X-Metabase-SDK-JWT-Hash": hash }),
  };
}

// Export the function to be called explicitly
export { waitForAuthConfigAndStartEarlyAuthFlow };
