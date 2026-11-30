import {
  dependenciesSectionLayout,
  dependenciesUpsellPage,
} from "metabase/data-studio/routes";
import { Route } from "metabase/router";
import { featureGatedRoute } from "metabase-enterprise/settings/feature-gated-route";

import { loadDependencyGraphPage } from "./lazy";

const dependencyGraphPage = () =>
  loadDependencyGraphPage().then(({ DependencyGraphPage }) => ({
    Component: DependencyGraphPage,
  }));

/**
 * Without the feature the section layout renders the upsell page, which has no
 * `Outlet`, so the graph below it never shows. The graph is gated too, so its
 * chunk does not download under the upsell.
 */
export function getDataStudioDependencyRoutes() {
  return (
    <Route
      path="dependencies"
      lazy={featureGatedRoute(
        "dependencies",
        dependenciesSectionLayout,
        dependenciesUpsellPage,
      )}
    >
      <Route
        index
        lazy={featureGatedRoute("dependencies", dependencyGraphPage)}
      />
    </Route>
  );
}
