import type { DataTestRunDetail } from "metabase-types/api";

import { useRouteDataTestRun } from "../../hooks/use-route-data-test-run";
import { useRouteTableItemTest } from "../../hooks/use-route-table-item-test";
import type { TableItemKind } from "../../table-items";
import { DataTestPage } from "../DataTestPage";
import { TableItemTestHeader } from "../TableItemTestHeader";

type TableItemTestPageProps = {
  readonly kind: TableItemKind;
  readonly view: "overview" | "runs";
};

export function TableItemTestPage({ kind, view }: TableItemTestPageProps) {
  const routeTest = useRouteTableItemTest(kind);

  return <TableItemTestView kind={kind} view={view} routeTest={routeTest} />;
}

type TableItemTestRunPageProps = {
  readonly kind: TableItemKind;
};

export function TableItemTestRunPage({ kind }: TableItemTestRunPageProps) {
  const routeTest = useRouteTableItemTest(kind);
  const {
    run,
    isLoading: isLoadingRun,
    error: runError,
  } = useRouteDataTestRun(kind, routeTest.test?.id);

  return (
    <TableItemTestView
      kind={kind}
      view="run"
      routeTest={{
        ...routeTest,
        isLoading: routeTest.isLoading || isLoadingRun,
        error: routeTest.error ?? runError,
      }}
      run={run}
    />
  );
}

type TableItemTestViewProps = {
  readonly kind: TableItemKind;
  readonly view: "overview" | "runs" | "run";
  readonly routeTest: ReturnType<typeof useRouteTableItemTest>;
  readonly run?: DataTestRunDetail;
};

function TableItemTestView({
  kind,
  view,
  routeTest: { item, table, test, urls, isLoading, error },
  run,
}: TableItemTestViewProps) {
  const hasSubject = item !== undefined && table !== undefined && urls !== null;

  return (
    <DataTestPage
      testType={kind}
      view={view}
      subject={hasSubject ? { item, table, urls } : undefined}
      test={test}
      run={run}
      isLoading={isLoading}
      error={error}
      renderHeader={({ item, table, urls }, test) => (
        <TableItemTestHeader
          kind={kind}
          item={item}
          table={table}
          test={test}
          urls={urls}
          selectedTab={view === "overview" ? "overview" : "runs"}
          run={run}
        />
      )}
    />
  );
}
