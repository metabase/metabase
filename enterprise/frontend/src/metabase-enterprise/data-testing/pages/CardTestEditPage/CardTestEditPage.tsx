import { skipToken, useGetCardQuery } from "metabase/api";
import { Link } from "metabase/common/components/Link";
import { useParams } from "metabase/router";
import * as Urls from "metabase/urls";
import { DataStudioMetricBreadcrumbs } from "metabase-enterprise/data-studio/library/metrics/components/DataStudioMetricBreadcrumbs";

import { DataTestEditPage } from "../../components/DataTestEditPage";
import { useRouteDataTestEdit } from "../../hooks/use-route-data-test-edit";

type CardTestEditPageParams = {
  cardId: string;
};

export function CardTestEditPage() {
  const params = useParams<CardTestEditPageParams>();
  const cardId = Urls.extractEntityId(params.cardId);
  const {
    currentData: card,
    isFetching: isFetchingCard,
    error: cardError,
  } = useGetCardQuery(cardId !== undefined ? { id: cardId } : skipToken);
  const {
    isNew,
    test,
    isLoading: isLoadingTest,
    error: testError,
  } = useRouteDataTestEdit("card", cardId);

  return (
    <DataTestEditPage
      testType="card"
      subject={card}
      subjectId={cardId}
      isNew={isNew}
      test={test}
      isLoading={(isFetchingCard && !card) || isLoadingTest}
      error={cardError ?? testError}
      renderBreadcrumbs={(card, testBreadcrumbs) => (
        <DataStudioMetricBreadcrumbs card={card}>
          <Link to={Urls.dataStudioMetricTestList(card.id)}>{card.name}</Link>
          {testBreadcrumbs}
        </DataStudioMetricBreadcrumbs>
      )}
    />
  );
}
