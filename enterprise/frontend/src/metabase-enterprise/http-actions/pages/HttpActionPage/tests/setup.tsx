import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  countRequests,
  getRouteRequestBodies,
  setupActionProvidersEndpoint,
  setupHttpRequestItemsEndpoints,
  setupListDataAppsEndpoint,
  setupResolveHttpActionEndpoint,
} from "__support__/server-mocks";
import { mockRemoteSyncSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { Outlet, Route } from "metabase/router";
import type {
  ActionProvider,
  DataApp,
  HttpRequestEnv,
  HttpRequestSecret,
} from "metabase-types/api";
import { createMockUser } from "metabase-types/api/mocks";

import { getDataStudioHttpActionRoutes } from "../../../routes";

export type SetupHttpActionPageOpts = {
  initialRoute: string;
  providers: ActionProvider[];
  providersDelayMs?: number;
  /** What `POST /api/ee/http-action/resolve` answers; a page that resolves nothing needs none. */
  resolution?: Parameters<typeof setupResolveHttpActionEndpoint>[0];
  apps?: DataApp[];
  secrets?: HttpRequestSecret[];
  envs?: HttpRequestEnv[];
  isRemoteSyncReadOnly?: boolean;
};

/** Renders the HTTP action routes for an admin, with every endpoint the action pages call but the actions' own. */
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
  setupHttpRequestItemsEndpoints("secret", secrets);
  setupHttpRequestItemsEndpoints("env", envs);
  if (resolution !== undefined) {
    setupResolveHttpActionEndpoint(resolution);
  }
  setupListDataAppsEndpoint(apps);
  const state = createMockState({
    currentUser: createMockUser({ is_superuser: true }),
    settings: mockRemoteSyncSettings(isRemoteSyncReadOnly),
  });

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

/** Clicks Save, and returns the body of the next request that the route named `routeName` answers. */
export async function saveAndGetBody(routeName: string): Promise<unknown> {
  const count = fetchMock.callHistory.calls(routeName).length;
  await userEvent.click(screen.getByRole("button", { name: "Save" }));
  await waitFor(() =>
    expect(fetchMock.callHistory.calls(routeName)).toHaveLength(count + 1),
  );
  return getRouteRequestBodies(routeName)[count];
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

/** Clicks the one button in `container` with the accessible name `name`; fails when there is none or more than one. */
export async function clickButton(
  container: HTMLElement,
  name: string | RegExp,
) {
  await userEvent.click(within(container).getByRole("button", { name }));
}

/** The 400 answer of a server that refuses a request with `errors`, keyed by the field each is about. */
export function refusal(errors: Record<string, string>) {
  return { status: 400, body: { errors } };
}

/** The number of `POST /api/ee/http-action/resolve` requests so far. */
export function getResolveCount() {
  return countRequests("POST", "/api/ee/http-action/resolve");
}
