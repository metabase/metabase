import { CardTestHeader } from "../../components/CardTestHeader";
import { DataTestPage } from "../../components/DataTestPage";
import { useRouteCardTest } from "../../hooks/use-route-card-test";

export function CardTestOverviewPage() {
  const { card, test, isLoading, error } = useRouteCardTest();

  return (
    <DataTestPage
      testType="card"
      view="overview"
      test={test}
      isLoading={isLoading}
      error={error}
      header={
        card !== undefined &&
        test !== undefined && (
          <CardTestHeader card={card} test={test} selectedTab="overview" />
        )
      }
    />
  );
}
