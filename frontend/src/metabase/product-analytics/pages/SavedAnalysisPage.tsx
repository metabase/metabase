import { t } from "ttag";

import { skipToken, useGetCardQuery } from "metabase/api";
import ErrorBoundary from "metabase/common/components/ErrorBoundary";
import { NotFound, Unauthorized } from "metabase/common/components/ErrorPages";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { Navigate, useParams } from "metabase/router";
import * as Urls from "metabase/urls";
import { is403Error, isResourceNotFoundError } from "metabase/utils/errors";

import { AnalysisWorkspace } from "../components/AnalysisWorkspace";

/**
 * A saved analysis, by its card's id. Any other card opens in the query
 * builder.
 */
export const SavedAnalysisPage = () => {
  const { cardId } = useParams<{ cardId: string }>();
  const id = Urls.extractEntityId(cardId);
  // `currentData`, not `data`: `data` keeps the previous card while another
  // loads.
  const { currentData: card, error } = useGetCardQuery(
    id !== undefined ? { id } : skipToken,
  );

  if (id === undefined || isResourceNotFoundError(error)) {
    return <NotFound />;
  }
  if (is403Error(error)) {
    return <Unauthorized />;
  }
  if (card === undefined) {
    return (
      <LoadingAndErrorWrapper loading={error === undefined} error={error} />
    );
  }
  if (card.type !== "product-analysis") {
    return <Navigate to={Urls.card(card)} replace />;
  }
  const productAnalysis = card.product_analysis;
  if (productAnalysis == null) {
    return (
      <LoadingAndErrorWrapper
        loading={false}
        error={t`This analysis is missing its settings.`}
      />
    );
  }

  return (
    <ErrorBoundary key={card.id}>
      <AnalysisWorkspace
        kind={productAnalysis.kind}
        tableId={card.table_id}
        saved={{ card, productAnalysis }}
      />
    </ErrorBoundary>
  );
};
