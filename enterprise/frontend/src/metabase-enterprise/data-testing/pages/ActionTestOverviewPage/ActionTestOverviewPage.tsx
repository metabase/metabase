import { ActionTestHeader } from "../../components/ActionTestHeader";
import { DataTestPage } from "../../components/DataTestPage";
import { useRouteActionTest } from "../../hooks/use-route-action-test";

export function ActionTestOverviewPage() {
  const { action, test, isLoading, error } = useRouteActionTest();

  return (
    <DataTestPage
      testType="action"
      view="overview"
      test={test}
      isLoading={isLoading}
      error={error}
      subject={action}
      renderHeader={(action, test) => (
        <ActionTestHeader action={action} test={test} selectedTab="overview" />
      )}
    />
  );
}
