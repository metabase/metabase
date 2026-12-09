import userEvent from "@testing-library/user-event";
import { useContext } from "react";

import {
  setupDataAppEndpoint,
  setupDatabaseListEndpoint,
  setupHttpRequestItemsEndpoints,
  setupHttpServicesEndpoints,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  within,
} from "__support__/ui";
import { PLUGIN_DEPENDENCIES } from "metabase/plugins";
import { Outlet, Route } from "metabase/router";
import { getDataStudioDataAppRoutes } from "metabase-enterprise/data-apps/data-studio/routes";
import type {
  HttpRequestSecret,
  HttpRequestVariable,
  HttpService,
} from "metabase-types/api";
import { createMockDataApp, createMockUser } from "metabase-types/api/mocks";

/** The app whose collection holds the actions. */
export const DEAL_DESK_APP = createMockDataApp({
  slug: "deal-desk",
  name: "Deal desk",
  resource_collection_id: 12,
});

export type SetupHttpActionPageOpts = {
  initialRoute: string;
  /** The services; the secrets and variables are those of the service with id 1. */
  services: HttpService[];
  secrets?: HttpRequestSecret[];
  variables?: HttpRequestVariable[];
  /** Turns the dependencies plugin on, with the stub of [[setupDependencyGraphStub]] as the graph. */
  hasDependencies?: boolean;
};

function DependencyGraphPageStub() {
  const { baseUrl, defaultEntry } = useContext(
    PLUGIN_DEPENDENCIES.DependencyGraphPageContext,
  );
  return (
    <div data-testid="dependency-graph">
      {`The graph of ${defaultEntry?.type} ${defaultEntry?.id} at ${baseUrl}`}
    </div>
  );
}

/**
 * Turns the dependencies plugin on, with a stub of the graph page that says where the graph starts and the URL it
 * navigates under; `reinitialize` turns it off.
 */
export function setupDependencyGraphStub() {
  PLUGIN_DEPENDENCIES.isEnabled = true;
  PLUGIN_DEPENDENCIES.DependencyGraphPage = DependencyGraphPageStub;
}

/**
 * Renders the data app routes of Data Studio, for an admin, with every endpoint an app's HTTP action page calls but
 * the actions' own.
 */
export function setupHttpActionPage({
  initialRoute,
  services,
  secrets = [],
  variables = [],
  hasDependencies = false,
}: SetupHttpActionPageOpts) {
  mockGetBoundingClientRect({ width: 1000, height: 1000 });
  setupDataAppEndpoint(DEAL_DESK_APP);
  // the route's action pages read them for a query action
  setupDatabaseListEndpoint([]);
  setupHttpServicesEndpoints(services);
  setupHttpRequestItemsEndpoints(1, "secret", secrets);
  setupHttpRequestItemsEndpoints(1, "variable", variables);
  const state = createMockState({
    currentUser: createMockUser({ is_superuser: true }),
  });

  if (hasDependencies) {
    setupDependencyGraphStub();
  }

  const { router } = renderWithProviders(
    <Route path="/data-studio">{getDataStudioDataAppRoutes(Outlet)}</Route>,
    {
      withRouter: true,
      withUndos: true,
      initialRoute,
      storeInitialState: state,
    },
  );

  return { router };
}

/** Clicks the one button in `container` with the accessible name `name`; fails when there is none or more than one. */
export async function clickButton(
  container: HTMLElement,
  name: string | RegExp,
) {
  await userEvent.click(within(container).getByRole("button", { name }));
}
