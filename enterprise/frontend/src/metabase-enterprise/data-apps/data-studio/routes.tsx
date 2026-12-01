import type { ComponentType } from "react";

import { dataAppsUpsellPage } from "metabase/data-studio/routes";
import { PLUGIN_DEPENDENCIES } from "metabase/plugins";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import {
  featureGate,
  featureGatedRoute,
} from "metabase-enterprise/settings/feature-gated-route";

const sectionLayout = () =>
  import(
    /* webpackChunkName: "data-studio-data-apps" */ "./pages/DataAppsSectionLayout"
  ).then(({ DataAppsSectionLayout }) => ({ Component: DataAppsSectionLayout }));

const listPage = () =>
  import(
    /* webpackChunkName: "data-studio-data-apps" */ "./pages/DataAppListPage"
  ).then(({ DataAppListPage }) => ({ Component: DataAppListPage }));

const overviewPage = () =>
  import(
    /* webpackChunkName: "data-studio-data-apps" */ "./pages/DataAppOverviewPage"
  ).then(({ DataAppOverviewPage }) => ({ Component: DataAppOverviewPage }));

const questionsPage = () =>
  import(
    /* webpackChunkName: "data-studio-data-apps" */ "./pages/DataAppQuestionsPage"
  ).then(({ DataAppQuestionsPage }) => ({ Component: DataAppQuestionsPage }));

const actionsPage = () =>
  import(
    /* webpackChunkName: "data-studio-data-apps" */ "./pages/DataAppActionsPage"
  ).then(({ DataAppActionsPage }) => ({ Component: DataAppActionsPage }));

const questionPage = () =>
  import(
    /* webpackChunkName: "data-studio-data-apps" */ "./pages/DataAppQuestionPage"
  ).then(({ DataAppQuestionPage }) => ({ Component: DataAppQuestionPage }));

const questionDependenciesPage = () =>
  import(
    /* webpackChunkName: "data-studio-data-apps" */ "./pages/DataAppQuestionDependenciesPage"
  ).then(({ DataAppQuestionDependenciesPage }) => ({
    Component: DataAppQuestionDependenciesPage,
  }));

const permissionsPage = () =>
  import(
    /* webpackChunkName: "data-studio-data-apps" */ "./pages/DataAppPermissionsPage"
  ).then(({ DataAppPermissionsPage }) => ({
    Component: DataAppPermissionsPage,
  }));

const actionDefinitionPage = () =>
  import(
    /* webpackChunkName: "data-studio-data-apps" */ "./pages/DataAppActionDefinitionPage"
  ).then(({ DataAppActionDefinitionPage }) => ({
    Component: DataAppActionDefinitionPage,
  }));

const actionFieldsPage = () =>
  import(
    /* webpackChunkName: "data-studio-data-apps" */ "./pages/DataAppActionFieldsPage"
  ).then(({ DataAppActionFieldsPage }) => ({
    Component: DataAppActionFieldsPage,
  }));

const actionDependenciesPage = () =>
  import(
    /* webpackChunkName: "data-studio-data-apps" */ "./pages/DataAppActionDependenciesPage"
  ).then(({ DataAppActionDependenciesPage }) => ({
    Component: DataAppActionDependenciesPage,
  }));

/** Each page follows the feature its section is gated on. */
const gated = featureGate("data-apps");

export function getDataStudioDataAppRoutes(IsAdmin: ComponentType) {
  return (
    <Route path={Urls.DATA_APP_URL_SEGMENT} element={<IsAdmin />}>
      <Route
        lazy={featureGatedRoute("data-apps", sectionLayout, dataAppsUpsellPage)}
      >
        <Route index lazy={gated(listPage)} />
        <Route path=":slug" lazy={gated(overviewPage)} />
        <Route path=":slug/questions" lazy={gated(questionsPage)} />
        <Route path=":slug/actions" lazy={gated(actionsPage)} />
        <Route path=":slug/permissions" lazy={gated(permissionsPage)} />
        <Route path=":slug/questions/:cardId" lazy={gated(questionPage)} />
        <Route
          path=":slug/questions/:cardId/dependencies"
          lazy={gated(questionDependenciesPage)}
        >
          <Route index element={<PLUGIN_DEPENDENCIES.DependencyGraphPage />} />
        </Route>
        <Route
          path=":slug/actions/:actionId"
          lazy={gated(actionDefinitionPage)}
        />
        <Route
          path=":slug/actions/:actionId/fields"
          lazy={gated(actionFieldsPage)}
        />
        <Route
          path=":slug/actions/:actionId/fields/:fieldId"
          lazy={gated(actionFieldsPage)}
        />
        <Route
          path=":slug/actions/:actionId/dependencies"
          lazy={gated(actionDependenciesPage)}
        >
          <Route index element={<PLUGIN_DEPENDENCIES.DependencyGraphPage />} />
        </Route>
      </Route>
    </Route>
  );
}
