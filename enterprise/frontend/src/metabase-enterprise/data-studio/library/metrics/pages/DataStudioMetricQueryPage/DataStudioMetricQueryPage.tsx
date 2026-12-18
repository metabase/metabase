import { useDefinitionVariant } from "metabase/common/metrics/definition-prototype";
import { MetricQueryPage } from "metabase/metrics/pages/MetricQueryPage";
import { DefinitionVariantBar } from "metabase/prototypes/metrics/definition_variants/DefinitionVariantBar";

import { DataStudioMetricBreadcrumbs } from "../../components/DataStudioMetricBreadcrumbs";
import { PrototypeMetricDefinition } from "../../components/PrototypeMetricDefinition";
import { dataStudioMetricUrls } from "../../urls";

export function DataStudioMetricQueryPage() {
  const variant = useDefinitionVariant();

  return (
    <>
      {variant === "current" ? (
        <MetricQueryPage
          urls={dataStudioMetricUrls}
          showAppSwitcher
          showDataStudioLink={false}
          renderBreadcrumbs={(card) => (
            <DataStudioMetricBreadcrumbs card={card} />
          )}
        />
      ) : (
        <PrototypeMetricDefinition
          key={variant}
          variant={variant}
          tab="Definition"
        />
      )}
      <DefinitionVariantBar />
    </>
  );
}
