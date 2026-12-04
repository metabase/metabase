import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupActionProvidersEndpoint,
  setupHttpRequestEnvsEndpoint,
  setupHttpRequestSecretsEndpoint,
  setupResolveHttpActionEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
} from "__support__/ui";
import { PLUGIN_DATA_APPS } from "metabase/plugins";
import { Outlet, Route } from "metabase/router";
import type {
  ActionProvider,
  DataApp,
  HttpRequestEnv,
  HttpRequestSecret,
} from "metabase-types/api";
import {
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { getDataStudioHttpActionRoutes } from "../../../routes";

export type SetupHttpActionPageOpts = {
  initialRoute: string;
  providers: ActionProvider[];
  providersDelayMs?: number;
  resolution: Parameters<typeof setupResolveHttpActionEndpoint>[0];
  apps?: DataApp[];
  secrets?: HttpRequestSecret[];
  envs?: HttpRequestEnv[];
  isRemoteSyncReadOnly?: boolean;
};

/** Renders the HTTP action routes for an admin, with every endpoint the action pages read but the actions' own. */
export function setupHttpActionPage({
  initialRoute,
  providers,
  providersDelayMs,
  resolution,
  apps = [],
  secrets = [],
  envs = [],
  isRemoteSyncReadOnly = false,
}: SetupHttpActionPageOpts) {
  mockGetBoundingClientRect({ width: 1000, height: 1000 });
  setupActionProvidersEndpoint(providers, { delay: providersDelayMs });
  setupHttpRequestSecretsEndpoint(secrets);
  setupHttpRequestEnvsEndpoint(envs);
  setupResolveHttpActionEndpoint(resolution);
  PLUGIN_DATA_APPS.useDataApps = () => ({ data: apps, isLoading: false });
  // the plugin reads the token features that `mockSettings` sets
  const state = createMockState({
    currentUser: createMockUser({ is_superuser: true }),
    settings: mockSettings({
      "remote-sync-enabled": isRemoteSyncReadOnly,
      "remote-sync-type": isRemoteSyncReadOnly ? "read-only" : undefined,
      "token-features": createMockTokenFeatures({
        remote_sync: isRemoteSyncReadOnly,
      }),
    }),
  });
  if (isRemoteSyncReadOnly) {
    setupEnterpriseOnlyPlugin("remote_sync");
  }

  const { router } = renderWithProviders(
    <Route path="/data-studio">{getDataStudioHttpActionRoutes(Outlet)}</Route>,
    {
      withRouter: true,
      withUndos: true,
      initialRoute,
      storeInitialState: state,
    },
  );

  return { router };
}

export function getLastRequestBody(routeName: string): unknown {
  const body = fetchMock.callHistory.lastCall(routeName)?.options.body;
  return body === undefined ? undefined : JSON.parse(String(body));
}

export async function pickOption(label: string, option: string) {
  await userEvent.click(screen.getByLabelText(label));
  await userEvent.click(await screen.findByRole("option", { name: option }));
}

export async function replaceText(element: HTMLElement, text: string) {
  await userEvent.clear(element);
  await userEvent.click(element);
  await userEvent.paste(text);
}
