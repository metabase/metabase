import { DataTestPage } from "../../components/DataTestPage";
import { TransformTestHeader } from "../../components/TransformTestHeader";
import { useRouteTransformTest } from "../../hooks/use-route-transform-test";

export function TransformTestRunsPage() {
  const { transform, test, isLoading, error } = useRouteTransformTest();

  return (
    <DataTestPage
      testType="transform"
      view="runs"
      subject={transform}
      test={test}
      isLoading={isLoading}
      error={error}
      renderHeader={(transform, test) => (
        <TransformTestHeader
          transform={transform}
          test={test}
          selectedTab="runs"
        />
      )}
    />
  );
}
