import { Link } from "metabase/common/components/Link";
import * as Urls from "metabase/urls";
import { DataStudioMetricBreadcrumbs } from "metabase-enterprise/data-studio/library/metrics/components/DataStudioMetricBreadcrumbs";

import { DataTestEditPage } from "../../components/DataTestEditPage";
import { useRouteCard } from "../../hooks/use-route-card-test";

export function CardTestEditPage() {
  const { cardId, card, isLoading, error } = useRouteCard();

  return (
    <DataTestEditPage
      testType="card"
      subject={card}
      subjectId={cardId}
      isLoading={isLoading}
      error={error}
      renderBreadcrumbs={(card, testBreadcrumbs) => (
        <DataStudioMetricBreadcrumbs card={card}>
          <Link to={Urls.dataStudioMetricTestList(card.id)}>{card.name}</Link>
          {testBreadcrumbs}
        </DataStudioMetricBreadcrumbs>
      )}
    />
  );
}
