import userEvent from "@testing-library/user-event";
import { useContext } from "react";

import {
  setupCollectionByIdEndpoint,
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
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import { getDataStudioActionRoutes } from "metabase/data-studio/actions/routes";
import { PLUGIN_DATA_APPS, PLUGIN_DEPENDENCIES } from "metabase/plugins";
import { Outlet, Route } from "metabase/router";
import type {
  HttpRequestSecret,
  HttpRequestVariable,
  HttpService,
} from "metabase-types/api";
import { createMockCollection, createMockUser } from "metabase-types/api/mocks";

import { getServiceRoutes } from "../../../routes";
import { HttpActionPage } from "../HttpActionPage";

export type SetupHttpActionPageOpts = {
  initialRoute: string;
  services: HttpService[];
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
 * Renders the Data actions routes of Data Studio, for an admin, with the HTTP action page in its plugin slot and every
 * endpoint the page calls but the actions' own.
 */
export function setupHttpActionPage({
  initialRoute,
  services,
  hasDependencies = false,
}: SetupHttpActionPageOpts) {
  mockGetBoundingClientRect({ width: 1000, height: 1000 });
  PLUGIN_DATA_APPS.HttpActionPage = HttpActionPage;
  setupCollectionByIdEndpoint({
    collections: [createMockCollection(ROOT_COLLECTION)],
  });
  // the route's action pages read them for a query action
  setupDatabaseListEndpoint([]);
  setupHttpServicesEndpoints(services);
  setupHttpRequestItemsEndpoints(1, "secret", []);
  setupHttpRequestItemsEndpoints(1, "variable", []);
  const state = createMockState({
    currentUser: createMockUser({ is_superuser: true }),
  });

  if (hasDependencies) {
    setupDependencyGraphStub();
  }

  const { router } = renderWithProviders(
    <Route path="/data-studio">{getDataStudioActionRoutes(Outlet)}</Route>,
    {
      withRouter: true,
      withUndos: true,
      initialRoute,
      storeInitialState: state,
    },
  );

  return { router };
}

type SetupServiceRoutesOpts = {
  initialRoute: string;
  services: HttpService[];
  /** The secrets and variables of the service with id 1. */
  secrets?: HttpRequestSecret[];
  variables?: HttpRequestVariable[];
};

/** Renders the routes under `/data-studio/services` at `initialRoute`, for an admin. */
export function setupServiceRoutes({
  initialRoute,
  services,
  secrets = [],
  variables = [],
}: SetupServiceRoutesOpts) {
  mockGetBoundingClientRect({ width: 1000, height: 1000 });
  setupHttpServicesEndpoints(services);
  setupHttpRequestItemsEndpoints(1, "secret", secrets);
  setupHttpRequestItemsEndpoints(1, "variable", variables);

  return renderWithProviders(
    <Route path="/data-studio/services">{getServiceRoutes(Outlet)}</Route>,
    {
      withRouter: true,
      withUndos: true,
      initialRoute,
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: true }),
      }),
    },
  );
}

/** Clicks the one button in `container` with the accessible name `name`; fails when there is none or more than one. */
export async function clickButton(
  container: HTMLElement,
  name: string | RegExp,
) {
  await userEvent.click(within(container).getByRole("button", { name }));
}
