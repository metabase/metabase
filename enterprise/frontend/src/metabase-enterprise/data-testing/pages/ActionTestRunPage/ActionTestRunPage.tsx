import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { Center } from "metabase/ui";

import { ActionTestHeader } from "../../components/ActionTestHeader";
import { DataTestRun } from "../../components/DataTestRun";
import { useRouteActionTest } from "../../hooks/use-route-action-test";
import { useRouteDataTestRun } from "../../hooks/use-route-data-test-run";

export function ActionTestRunPage() {
  const { action, test, isLoading, error } = useRouteActionTest();
  const {
    run,
    isLoading: isLoadingRun,
    error: runError,
  } = useRouteDataTestRun("action", test?.id);

  const isReady =
    action !== undefined &&
    test !== undefined &&
    run !== undefined &&
    !isLoading &&
    !isLoadingRun &&
    !error;

  if (!isReady) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper
          loading={isLoading || isLoadingRun}
          error={error ?? runError}
        />
      </Center>
    );
  }

  return (
    <PageContainer data-testid="action-test-run">
      <ActionTestHeader
        action={action}
        test={test}
        selectedTab="runs"
        run={run}
      />
      <DataTestRun testType="action" test={test} run={run} />
    </PageContainer>
  );
}
