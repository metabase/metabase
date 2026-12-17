import { DataTestPage } from "../../components/DataTestPage";
import { TransformTestHeader } from "../../components/TransformTestHeader";
import { useRouteDataTestRun } from "../../hooks/use-route-data-test-run";
import { useRouteTransformTest } from "../../hooks/use-route-transform-test";

export function TransformTestRunPage() {
  const { transform, test, isLoading, error } = useRouteTransformTest();
  const {
    run,
    isLoading: isLoadingRun,
    error: runError,
  } = useRouteDataTestRun("transform", test?.id);

  return (
    <DataTestPage
      testType="transform"
      view="run"
      subject={transform}
      test={test}
      run={run}
      isLoading={isLoading || isLoadingRun}
      error={error ?? runError}
      renderHeader={(transform, test) => (
        <TransformTestHeader
          transform={transform}
          test={test}
          selectedTab="runs"
          run={run}
        />
      )}
    />
  );
}
