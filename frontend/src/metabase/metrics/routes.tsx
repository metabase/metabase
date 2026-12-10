/* eslint-disable boundaries/element-types -- throwaway prototype: the main-app metric pages load through the non-admin prototype. */
import type { ComponentType } from "react";

import { PLUGIN_DEPENDENCIES } from "metabase/plugins";
import { Route, registerPagePrefetch } from "metabase/router";

/**
 * The metric pages, in their own chunk. Several of them render a visualization.
 *
 * Every loader names the same chunk, so the whole section arrives in one
 * request. These pages are tabs of one metric, and moving between them should
 * not cost a fetch each time.
 *
 * No prefetch registration for the per-metric pages: their paths carry the card
 * id before the segment that names the page, and the registry matches on a
 * prefix, so any prefix short enough to match would cover every metric page.
 */
/** Prototype: the floating bar that switches to Iteration 6 for a non-admin. */
const nonAdminPages = () =>
  import(
    /* webpackChunkName: "metrics" */ "metabase/prototypes/metrics/non_admin/NonAdminMetricPages"
  );

const withBar = (Page: ComponentType) =>
  nonAdminPages().then(({ withMainAppBar }) => ({
    Component: withMainAppBar(Page),
  }));

const newMetricPage = () =>
  import(/* webpackChunkName: "metrics" */ "./pages/NewMetricPage").then(
    ({ NewMetricPage }) => ({
      Component: NewMetricPage,
    }),
  );

const metricAboutPage = () =>
  import(/* webpackChunkName: "metrics" */ "./pages/MetricAboutPage").then(
    ({ MetricAboutPage }) => withBar(MetricAboutPage),
  );

const metricOverviewPage = () =>
  import(/* webpackChunkName: "metrics" */ "./pages/MetricOverviewPage").then(
    ({ MetricOverviewPage }) => withBar(MetricOverviewPage),
  );

const metricQueryPage = () =>
  nonAdminPages().then(({ MainMetricQueryPage }) => ({
    Component: MainMetricQueryPage,
  }));

const metricDimensionsPage = () =>
  nonAdminPages().then(({ MainMetricDimensionsPage }) => ({
    Component: MainMetricDimensionsPage,
  }));

const metricTreePage = () =>
  nonAdminPages().then(({ MainMetricTreePage }) => ({
    Component: MainMetricTreePage,
  }));

const metricDependenciesPage = () =>
  import(
    /* webpackChunkName: "metrics" */ "./pages/MetricDependenciesPage"
  ).then(({ MetricDependenciesPage }) => withBar(MetricDependenciesPage));

const metricHistoryPage = () =>
  import(/* webpackChunkName: "metrics" */ "./pages/MetricHistoryPage").then(
    ({ MetricHistoryPage }) => withBar(MetricHistoryPage),
  );

registerPagePrefetch("/metric/new", newMetricPage);

export function getMetricRoutes() {
  return (
    <Route path="metric">
      <Route path="new" lazy={newMetricPage} />
      <Route path=":cardId" lazy={metricAboutPage} />
      <Route path=":cardId/overview" lazy={metricOverviewPage} />
      <Route path=":cardId/query" lazy={metricQueryPage} />
      <Route path=":cardId/dimensions" lazy={metricDimensionsPage} />
      {PLUGIN_DEPENDENCIES.isEnabled && (
        <Route path=":cardId/dependencies" lazy={metricDependenciesPage}>
          <Route index element={<PLUGIN_DEPENDENCIES.DependencyGraphPage />} />
        </Route>
      )}
      <Route path=":cardId/metric-tree" lazy={metricTreePage} />
      <Route path=":cardId/history" lazy={metricHistoryPage} />
    </Route>
  );
}
