import { Route } from "metabase/router";
import { featureGate } from "metabase-enterprise/settings/feature-gated-route";

const testListPage = () =>
  import(
    /* webpackChunkName: "data-testing" */ "./pages/TransformTestListPage"
  ).then(({ TransformTestListPage }) => ({
    Component: TransformTestListPage,
  }));

const testOverviewPage = () =>
  import(
    /* webpackChunkName: "data-testing" */ "./pages/TransformTestOverviewPage"
  ).then(({ TransformTestOverviewPage }) => ({
    Component: TransformTestOverviewPage,
  }));

const testRunsPage = () =>
  import(
    /* webpackChunkName: "data-testing" */ "./pages/TransformTestRunsPage"
  ).then(({ TransformTestRunsPage }) => ({
    Component: TransformTestRunsPage,
  }));

const gated = featureGate("transforms-testing");

export function getTransformTestRoutes() {
  return (
    <>
      <Route path=":transformId/tests" lazy={gated(testListPage)} />
      <Route path=":transformId/tests/:testId" lazy={gated(testOverviewPage)} />
      <Route
        path=":transformId/tests/:testId/runs"
        lazy={gated(testRunsPage)}
      />
    </>
  );
}
