import { useEffect, useState } from "react";

import { getUser, getUserIsAdmin } from "metabase/current-user";
import { type Location, Navigate, Outlet } from "metabase/router";
import { getAdminPaths } from "metabase/selectors/admin";
import { getCanAccessOnboardingPage } from "metabase/selectors/onboarding";
import { getSetting } from "metabase/settings";
import { replaceLocation } from "metabase/utils/dom";
import { isWithinIframe } from "metabase/utils/iframe";

import { createGuard, createRedirectGuard } from "./create-guard";
import {
  clearStoredRedirectUrl,
  getLoginUrl,
  getRedirectUrl,
  isBackendOnlyPath,
  resolveRedirectTarget,
} from "./redirect-target";

function FullPageRedirect({ to }: { to: string }): null {
  useEffect(() => {
    replaceLocation(to);
  }, [to]);
  return null;
}

function RedirectAfterLogin() {
  const [{ href, path, isInAppOrigin }] = useState(() =>
    resolveRedirectTarget(getRedirectUrl()),
  );
  const needsFullPageLoad = !isInAppOrigin || isBackendOnlyPath(path);

  useEffect(() => {
    clearStoredRedirectUrl();
  }, []);

  return needsFullPageLoad ? (
    <FullPageRedirect to={href} />
  ) : (
    <Navigate to={path} replace />
  );
}

const loginUrlWithRedirect = (location: Omit<Location, "query" | "action">) =>
  getLoginUrl(`${location.pathname}${location.search}${location.hash ?? ""}`);

/**
 * The building blocks features compose their own guards from. A feature guard
 * wraps its access check in `MetabaseIsSetup` + `UserIsAuthenticated` so an
 * unauthenticated visitor lands on login rather than on `/unauthorized`.
 */
export const MetabaseIsSetup = createRedirectGuard(
  (state) => getSetting(state, "has-user-setup"),
  "/setup",
);

export const AvailableInEmbedding = createRedirectGuard(
  () => !isWithinIframe(),
  "/unauthorized",
);

export const UserIsAuthenticated = createGuard(
  { isAllowed: (state) => !!getUser(state) },
  (location) => <Navigate to={loginUrlWithRedirect(location)} replace />,
);

const UserIsAdmin = createRedirectGuard(
  (state) => getUserIsAdmin(state),
  "/unauthorized",
);

const UserIsNotAuthenticated = createGuard(
  {
    isAllowed: (state) => !getUser(state),
    isAuthenticating: (state) =>
      state.auth.loginPending || !state.auth.redirect,
  },
  () => <RedirectAfterLogin />,
);

const UserCanAccessSettings = createRedirectGuard(
  (state) => (getAdminPaths(state)?.length ?? 0) > 0,
  "/unauthorized",
);

const UserCanAccessOnboarding = createRedirectGuard(
  (state) => getCanAccessOnboardingPage(state),
  "/",
);

export const IsAuthenticated = () => (
  <MetabaseIsSetup>
    <UserIsAuthenticated>
      <Outlet />
    </UserIsAuthenticated>
  </MetabaseIsSetup>
);

export const IsAdmin = () => (
  <MetabaseIsSetup>
    <UserIsAuthenticated>
      <UserIsAdmin>
        <Outlet />
      </UserIsAdmin>
    </UserIsAuthenticated>
  </MetabaseIsSetup>
);

export const IsNotAuthenticated = () => (
  <MetabaseIsSetup>
    <UserIsNotAuthenticated>
      <Outlet />
    </UserIsNotAuthenticated>
  </MetabaseIsSetup>
);

export const CanAccessSettings = () => (
  <MetabaseIsSetup>
    <UserIsAuthenticated>
      <UserCanAccessSettings>
        <Outlet />
      </UserCanAccessSettings>
    </UserIsAuthenticated>
  </MetabaseIsSetup>
);

export const CanAccessOnboarding = () => (
  <UserCanAccessOnboarding>
    <Outlet />
  </UserCanAccessOnboarding>
);
