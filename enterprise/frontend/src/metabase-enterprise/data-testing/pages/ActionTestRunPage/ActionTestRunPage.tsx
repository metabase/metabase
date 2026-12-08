import { ActionTestHeader } from "../../components/ActionTestHeader";
import { DataTestPage } from "../../components/DataTestPage";
import { useRouteActionTest } from "../../hooks/use-route-action-test";
import { useRouteDataTestRun } from "../../hooks/use-route-data-test-run";

export function ActionTestRunPage() {
  const { action, test, isLoading, error } = useRouteActionTest();
  const {
    run,
    isLoading: isLoadingRun,
    error: runError,
  } = useRouteDataTestRun("action", test?.id);

  return (
    <DataTestPage
      testType="action"
      view="run"
      test={test}
      run={run}
      isLoading={isLoading || isLoadingRun}
      error={error ?? runError}
      header={
        action !== undefined &&
        test !== undefined && (
          <ActionTestHeader
            action={action}
            test={test}
            selectedTab="runs"
            run={run}
          />
        )
      }
    />
  );
}
