import type { ComponentProps } from "react";

import { Route } from "metabase/router";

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

const testRunPage = () =>
  import(
    /* webpackChunkName: "data-testing" */ "./pages/TransformTestRunPage"
  ).then(({ TransformTestRunPage }) => ({
    Component: TransformTestRunPage,
  }));

const testEditPage = () =>
  import(
    /* webpackChunkName: "data-testing" */ "./pages/TransformTestEditPage"
  ).then(({ TransformTestEditPage }) => ({
    Component: TransformTestEditPage,
  }));

export function getTransformTestRoutes() {
  return (
    <>
      <Route path=":transformId/tests" lazy={testListPage} />
      <Route path=":transformId/tests/new" lazy={testEditPage} />
      <Route path=":transformId/tests/:testId/edit" lazy={testEditPage} />
      <Route path=":transformId/tests/:testId" lazy={testOverviewPage} />
      <Route path=":transformId/tests/:testId/runs" lazy={testRunsPage} />
      <Route path=":transformId/tests/:testId/runs/:runId" lazy={testRunPage} />
    </>
  );
}

const cardTestListPage = () =>
  import(
    /* webpackChunkName: "data-testing" */ "./pages/CardTestListPage"
  ).then(({ CardTestListPage }) => ({
    Component: CardTestListPage,
  }));

const cardTestOverviewPage = () =>
  import(
    /* webpackChunkName: "data-testing" */ "./pages/CardTestOverviewPage"
  ).then(({ CardTestOverviewPage }) => ({
    Component: CardTestOverviewPage,
  }));

const cardTestRunsPage = () =>
  import(
    /* webpackChunkName: "data-testing" */ "./pages/CardTestRunsPage"
  ).then(({ CardTestRunsPage }) => ({
    Component: CardTestRunsPage,
  }));

const cardTestRunPage = () =>
  import(/* webpackChunkName: "data-testing" */ "./pages/CardTestRunPage").then(
    ({ CardTestRunPage }) => ({
      Component: CardTestRunPage,
    }),
  );

const cardTestEditPage = () =>
  import(
    /* webpackChunkName: "data-testing" */ "./pages/CardTestEditPage"
  ).then(({ CardTestEditPage }) => ({
    Component: CardTestEditPage,
  }));

export function getMetricTestRoutes() {
  return (
    <>
      <Route path=":cardId/tests" lazy={cardTestListPage} />
      <Route path=":cardId/tests/new" lazy={cardTestEditPage} />
      <Route path=":cardId/tests/:testId/edit" lazy={cardTestEditPage} />
      <Route path=":cardId/tests/:testId" lazy={cardTestOverviewPage} />
      <Route path=":cardId/tests/:testId/runs" lazy={cardTestRunsPage} />
      <Route path=":cardId/tests/:testId/runs/:runId" lazy={cardTestRunPage} />
    </>
  );
}

const publishedTableSegmentTestListPage = () =>
  import(
    /* webpackChunkName: "data-testing" */ "./pages/SegmentTestListPage"
  ).then(({ PublishedTableSegmentTestListPage }) => ({
    Component: PublishedTableSegmentTestListPage,
  }));

const dataModelSegmentTestListPage = () =>
  import(
    /* webpackChunkName: "data-testing" */ "./pages/SegmentTestListPage"
  ).then(({ DataModelSegmentTestListPage }) => ({
    Component: DataModelSegmentTestListPage,
  }));

const segmentTestOverviewPage = () =>
  import(
    /* webpackChunkName: "data-testing" */ "./pages/SegmentTestOverviewPage"
  ).then(({ SegmentTestOverviewPage }) => ({
    Component: SegmentTestOverviewPage,
  }));

const segmentTestRunsPage = () =>
  import(
    /* webpackChunkName: "data-testing" */ "./pages/SegmentTestRunsPage"
  ).then(({ SegmentTestRunsPage }) => ({
    Component: SegmentTestRunsPage,
  }));

const segmentTestRunPage = () =>
  import(
    /* webpackChunkName: "data-testing" */ "./pages/SegmentTestRunPage"
  ).then(({ SegmentTestRunPage }) => ({
    Component: SegmentTestRunPage,
  }));

const segmentTestEditPage = () =>
  import(
    /* webpackChunkName: "data-testing" */ "./pages/SegmentTestEditPage"
  ).then(({ SegmentTestEditPage }) => ({
    Component: SegmentTestEditPage,
  }));

type LazyPage = ComponentProps<typeof Route>["lazy"];

type TableItemTestPages = {
  readonly listPage: LazyPage;
  readonly editPage: LazyPage;
  readonly overviewPage: LazyPage;
  readonly runsPage: LazyPage;
  readonly runPage: LazyPage;
};

function getTableItemTestRoutes(
  testsPath: string,
  { listPage, editPage, overviewPage, runsPage, runPage }: TableItemTestPages,
) {
  return (
    <>
      <Route path={testsPath} lazy={listPage} />
      <Route path={`${testsPath}/new`} lazy={editPage} />
      <Route path={`${testsPath}/:testId/edit`} lazy={editPage} />
      <Route path={`${testsPath}/:testId`} lazy={overviewPage} />
      <Route path={`${testsPath}/:testId/runs`} lazy={runsPage} />
      <Route path={`${testsPath}/:testId/runs/:runId`} lazy={runPage} />
    </>
  );
}

export function getPublishedTableSegmentTestRoutes() {
  return getTableItemTestRoutes(":tableId/segments/:segmentId/tests", {
    listPage: publishedTableSegmentTestListPage,
    editPage: segmentTestEditPage,
    overviewPage: segmentTestOverviewPage,
    runsPage: segmentTestRunsPage,
    runPage: segmentTestRunPage,
  });
}

export function getDataModelSegmentTestRoutes() {
  return getTableItemTestRoutes(
    "database/:databaseId/schema/:schemaId/table/:tableId/segments/:segmentId/tests",
    {
      listPage: dataModelSegmentTestListPage,
      editPage: segmentTestEditPage,
      overviewPage: segmentTestOverviewPage,
      runsPage: segmentTestRunsPage,
      runPage: segmentTestRunPage,
    },
  );
}

const actionTestListPage = () =>
  import(
    /* webpackChunkName: "data-testing" */ "./pages/ActionTestListPage"
  ).then(({ ActionTestListPage }) => ({
    Component: ActionTestListPage,
  }));

const actionTestOverviewPage = () =>
  import(
    /* webpackChunkName: "data-testing" */ "./pages/ActionTestOverviewPage"
  ).then(({ ActionTestOverviewPage }) => ({
    Component: ActionTestOverviewPage,
  }));

const actionTestRunsPage = () =>
  import(
    /* webpackChunkName: "data-testing" */ "./pages/ActionTestRunsPage"
  ).then(({ ActionTestRunsPage }) => ({
    Component: ActionTestRunsPage,
  }));

const actionTestRunPage = () =>
  import(
    /* webpackChunkName: "data-testing" */ "./pages/ActionTestRunPage"
  ).then(({ ActionTestRunPage }) => ({
    Component: ActionTestRunPage,
  }));

const actionTestEditPage = () =>
  import(
    /* webpackChunkName: "data-testing" */ "./pages/ActionTestEditPage"
  ).then(({ ActionTestEditPage }) => ({
    Component: ActionTestEditPage,
  }));

export function getActionTestRoutes() {
  return (
    <>
      <Route path=":actionId/tests" lazy={actionTestListPage} />
      <Route path=":actionId/tests/new" lazy={actionTestEditPage} />
      <Route path=":actionId/tests/:testId/edit" lazy={actionTestEditPage} />
      <Route path=":actionId/tests/:testId" lazy={actionTestOverviewPage} />
      <Route path=":actionId/tests/:testId/runs" lazy={actionTestRunsPage} />
      <Route
        path=":actionId/tests/:testId/runs/:runId"
        lazy={actionTestRunPage}
      />
    </>
  );
}

const publishedTableMeasureTestListPage = () =>
  import(
    /* webpackChunkName: "data-testing" */ "./pages/MeasureTestListPage"
  ).then(({ PublishedTableMeasureTestListPage }) => ({
    Component: PublishedTableMeasureTestListPage,
  }));

const dataModelMeasureTestListPage = () =>
  import(
    /* webpackChunkName: "data-testing" */ "./pages/MeasureTestListPage"
  ).then(({ DataModelMeasureTestListPage }) => ({
    Component: DataModelMeasureTestListPage,
  }));

const measureTestOverviewPage = () =>
  import(
    /* webpackChunkName: "data-testing" */ "./pages/MeasureTestOverviewPage"
  ).then(({ MeasureTestOverviewPage }) => ({
    Component: MeasureTestOverviewPage,
  }));

const measureTestRunsPage = () =>
  import(
    /* webpackChunkName: "data-testing" */ "./pages/MeasureTestRunsPage"
  ).then(({ MeasureTestRunsPage }) => ({
    Component: MeasureTestRunsPage,
  }));

const measureTestRunPage = () =>
  import(
    /* webpackChunkName: "data-testing" */ "./pages/MeasureTestRunPage"
  ).then(({ MeasureTestRunPage }) => ({
    Component: MeasureTestRunPage,
  }));

const measureTestEditPage = () =>
  import(
    /* webpackChunkName: "data-testing" */ "./pages/MeasureTestEditPage"
  ).then(({ MeasureTestEditPage }) => ({
    Component: MeasureTestEditPage,
  }));

export function getPublishedTableMeasureTestRoutes() {
  return getTableItemTestRoutes(":tableId/measures/:measureId/tests", {
    listPage: publishedTableMeasureTestListPage,
    editPage: measureTestEditPage,
    overviewPage: measureTestOverviewPage,
    runsPage: measureTestRunsPage,
    runPage: measureTestRunPage,
  });
}

export function getDataModelMeasureTestRoutes() {
  return getTableItemTestRoutes(
    "database/:databaseId/schema/:schemaId/table/:tableId/measures/:measureId/tests",
    {
      listPage: dataModelMeasureTestListPage,
      editPage: measureTestEditPage,
      overviewPage: measureTestOverviewPage,
      runsPage: measureTestRunsPage,
      runPage: measureTestRunPage,
    },
  );
}
