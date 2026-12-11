import { Route } from "metabase/router";

const testSuiteListPage = () =>
  import(/* webpackChunkName: "data-testing" */ "./TestSuiteListPage").then(
    ({ TestSuiteListPage }) => ({ Component: TestSuiteListPage }),
  );

const testSuiteOverviewPage = () =>
  import(/* webpackChunkName: "data-testing" */ "./TestSuiteOverviewPage").then(
    ({ TestSuiteOverviewPage }) => ({ Component: TestSuiteOverviewPage }),
  );

const testSuiteRunsPage = () =>
  import(/* webpackChunkName: "data-testing" */ "./TestSuiteRunsPage").then(
    ({ TestSuiteRunsPage }) => ({ Component: TestSuiteRunsPage }),
  );

const testSuiteRunPage = () =>
  import(/* webpackChunkName: "data-testing" */ "./TestSuiteRunPage").then(
    ({ TestSuiteRunPage }) => ({ Component: TestSuiteRunPage }),
  );

const testSuiteEditPage = () =>
  import(/* webpackChunkName: "data-testing" */ "./TestSuiteEditPage").then(
    ({ TestSuiteEditPage }) => ({ Component: TestSuiteEditPage }),
  );

export function getTestSuiteRoutes() {
  return (
    <Route path="test-suites">
      <Route index lazy={testSuiteListPage} />
      <Route path="new" lazy={testSuiteEditPage} />
      <Route path=":suiteId" lazy={testSuiteOverviewPage} />
      <Route path=":suiteId/runs" lazy={testSuiteRunsPage} />
      <Route path=":suiteId/runs/:runId" lazy={testSuiteRunPage} />
      <Route path=":suiteId/edit" lazy={testSuiteEditPage} />
    </Route>
  );
}
