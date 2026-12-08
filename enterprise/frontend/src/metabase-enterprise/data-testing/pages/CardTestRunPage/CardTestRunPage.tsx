import { CardTestHeader } from "../../components/CardTestHeader";
import { DataTestPage } from "../../components/DataTestPage";
import { useRouteCardTest } from "../../hooks/use-route-card-test";
import { useRouteDataTestRun } from "../../hooks/use-route-data-test-run";

export function CardTestRunPage() {
  const { card, test, isLoading, error } = useRouteCardTest();
  const {
    run,
    isLoading: isLoadingRun,
    error: runError,
  } = useRouteDataTestRun("card", test?.id);

  return (
    <DataTestPage
      testType="card"
      view="run"
      test={test}
      run={run}
      isLoading={isLoading || isLoadingRun}
      error={error ?? runError}
      header={
        card !== undefined &&
        test !== undefined && (
          <CardTestHeader
            card={card}
            test={test}
            selectedTab="runs"
            run={run}
          />
        )
      }
    />
  );
}
