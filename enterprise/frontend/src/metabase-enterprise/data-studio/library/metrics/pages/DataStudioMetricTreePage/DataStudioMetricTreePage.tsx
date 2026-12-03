import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import type { MetricPageParams } from "metabase/common/metrics/types";
import { MetricPageCard } from "metabase/metrics/components/MetricPageCard";
import { MetricPageShell } from "metabase/metrics/components/MetricPageShell";
import { InvestigationCanvas } from "metabase/prototypes/metrics/investigation_v3/InvestigationModePrototype";
import { useParams } from "metabase/router";

import { DataStudioMetricBreadcrumbs } from "../../components/DataStudioMetricBreadcrumbs";
import { dataStudioMetricUrls } from "../../urls";

/** The on-demand investigation prototype, on scripted data, as a metric tab. */
export function DataStudioMetricTreePage() {
  const { cardId } = useParams<MetricPageParams>();

  return (
    <MetricPageCard cardId={cardId}>
      {(card) => (
        <PageContainer>
          <MetricPageShell
            card={card}
            urls={dataStudioMetricUrls}
            renderBreadcrumbs={(metric) => (
              <DataStudioMetricBreadcrumbs card={metric} />
            )}
            showAppSwitcher
            showDataStudioLink={false}
          />
          <InvestigationCanvas flex={1} mih={640} />
        </PageContainer>
      )}
    </MetricPageCard>
  );
}
