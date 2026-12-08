import { ActionTestHeader } from "../../components/ActionTestHeader";
import { DataTestPage } from "../../components/DataTestPage";
import { useRouteActionTest } from "../../hooks/use-route-action-test";

export function ActionTestRunsPage() {
  const { action, test, isLoading, error } = useRouteActionTest();

  return (
    <DataTestPage
      testType="action"
      view="runs"
      test={test}
      isLoading={isLoading}
      error={error}
      header={
        action !== undefined &&
        test !== undefined && (
          <ActionTestHeader action={action} test={test} selectedTab="runs" />
        )
      }
    />
  );
}
