import { useEffect } from "react";

import {
  isTabReworkVariant,
  useDefinitionVariant,
} from "metabase/common/metrics/definition-prototype";
import type { MetricPageParams } from "metabase/common/metrics/types";
import { MetricAboutPage } from "metabase/metrics/pages/MetricAboutPage";
import { useNavigate, useParams } from "metabase/router";

import { DataStudioMetricBreadcrumbs } from "../../components/DataStudioMetricBreadcrumbs";
import { dataStudioMetricUrls } from "../../urls";

export function DataStudioMetricAboutPage() {
  const { cardId } = useParams<MetricPageParams>();
  const navigate = useNavigate();
  // Prototype: V7 tab rework has no About tab, so a metric opens on Definition.
  const isTabRework = isTabReworkVariant(useDefinitionVariant());

  useEffect(() => {
    if (isTabRework && cardId) {
      navigate(dataStudioMetricUrls.query(parseInt(cardId, 10)), {
        replace: true,
      });
    }
  }, [isTabRework, cardId, navigate]);

  if (isTabRework) {
    return null;
  }

  return (
    <MetricAboutPage
      urls={dataStudioMetricUrls}
      showAppSwitcher
      showDataStudioLink={false}
      renderBreadcrumbs={(card) => <DataStudioMetricBreadcrumbs card={card} />}
    />
  );
}
