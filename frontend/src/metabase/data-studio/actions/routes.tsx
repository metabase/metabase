import type { ComponentType } from "react";

import { ActionsSectionLayout } from "metabase/data-studio/app/pages/ActionsSectionLayout";
import {
  PLUGIN_DATA_APPS,
  PLUGIN_DATA_TESTING,
  PLUGIN_DEPENDENCIES,
} from "metabase/plugins";
import { Route } from "metabase/router";

/**
 * The action pages, in one chunk, so moving between an action's tabs costs no fetch. The Tests tab's pages live in
 * the `data-testing` chunk.
 */
const actionsPage = () =>
  import(/* webpackChunkName: "data-actions" */ "./pages/ActionListPage").then(
    ({ ActionListPage }) => ({ Component: ActionListPage }),
  );

const archivedActionListPage = () =>
  import(
    /* webpackChunkName: "data-actions" */ "./pages/ArchivedActionListPage"
  ).then(({ ArchivedActionListPage }) => ({
    Component: ArchivedActionListPage,
  }));

const newActionPage = () =>
  import(/* webpackChunkName: "data-actions" */ "./pages/NewActionPage").then(
    ({ NewActionPage }) => ({ Component: NewActionPage }),
  );

const actionPage = () =>
  import(
    /* webpackChunkName: "data-actions" */ "./pages/ActionPageDispatcher"
  ).then(({ ActionPageDispatcher }) => ({ Component: ActionPageDispatcher }));

const actionQueryPage = () =>
  import(
    /* webpackChunkName: "data-actions" */ "./pages/ActionDefinitionPage"
  ).then(({ ActionDefinitionPage }) => ({ Component: ActionDefinitionPage }));

const actionFieldsPage = () =>
  import(
    /* webpackChunkName: "data-actions" */ "./pages/ActionFieldsPage"
  ).then(({ ActionFieldsPage }) => ({ Component: ActionFieldsPage }));

const actionRunPage = () =>
  import(/* webpackChunkName: "data-actions" */ "./pages/ActionRunPage").then(
    ({ ActionRunPage }) => ({ Component: ActionRunPage }),
  );

const actionSettingsPage = () =>
  import(
    /* webpackChunkName: "data-actions" */ "./pages/ActionSettingsPage"
  ).then(({ ActionSettingsPage }) => ({ Component: ActionSettingsPage }));

export function getDataStudioActionRoutes(IsAdmin: ComponentType) {
  return (
    <Route path="actions" element={<ActionsSectionLayout />}>
      <Route index lazy={actionsPage} />
      <Route path="new" element={<IsAdmin />}>
        <Route index lazy={newActionPage} />
      </Route>
      <Route path="archived" lazy={archivedActionListPage} />
      <Route path=":actionId" lazy={actionPage} />
      <Route path=":actionId/edit" lazy={actionQueryPage} />
      <Route path=":actionId/fields" lazy={actionFieldsPage} />
      <Route path=":actionId/fields/:fieldId" lazy={actionFieldsPage} />
      <Route path=":actionId/run" lazy={actionRunPage} />
      <Route path=":actionId/settings" lazy={actionSettingsPage} />
      {PLUGIN_DATA_TESTING.getActionTestRoutes()}
      {/*
        an HTTP action's tabs, one route so that a test survives moving between them, and a query action's
        Dependencies tab, whose graph is the index route; the query action pages' static segments outrank it
      */}
      <Route path=":actionId/:tab" lazy={actionPage}>
        {PLUGIN_DEPENDENCIES.isEnabled && (
          <Route index element={<PLUGIN_DEPENDENCIES.DependencyGraphPage />} />
        )}
      </Route>
    </Route>
  );
}

/** The services of HTTP actions; none without the Data apps feature. */
export function getDataStudioServiceRoutes(IsAdmin: ComponentType) {
  const routes = PLUGIN_DATA_APPS.getServiceRoutes(IsAdmin);
  return routes === null ? null : <Route path="services">{routes}</Route>;
}
