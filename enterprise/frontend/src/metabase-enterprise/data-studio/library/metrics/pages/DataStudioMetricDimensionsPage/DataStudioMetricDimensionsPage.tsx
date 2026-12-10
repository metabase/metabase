import {
  useDefinitionVariant,
  useDimensionVariant,
} from "metabase/common/metrics/definition-prototype";
import { MetricDimensionsPage } from "metabase/metrics/pages/MetricDimensionsPage";
import { DefinitionVariantBar } from "metabase/prototypes/metrics/definition_variants/DefinitionVariantBar";

import { DataStudioMetricBreadcrumbs } from "../../components/DataStudioMetricBreadcrumbs";
import { PrototypeMetricDefinition } from "../../components/PrototypeMetricDefinition";
import { SideBySideDimensions } from "../../components/SideBySideDimensions";
import { dataStudioMetricUrls } from "../../urls";

export function DataStudioMetricDimensionsPage() {
  const variant = useDefinitionVariant();
  const dimensionVariant = useDimensionVariant();

  return (
    <>
      {dimensionVariant !== "none" ? (
        <SideBySideDimensions variant={dimensionVariant} />
      ) : variant === "v5" || variant === "v6" ? (
        <SideBySideDimensions variant="v5-dimensions" />
      ) : variant === "filters-in-pill" ? (
        <PrototypeMetricDefinition variant={variant} tab="Dimensions" />
      ) : (
        <MetricDimensionsPage
          urls={dataStudioMetricUrls}
          showAppSwitcher
          showDataStudioLink={false}
          renderBreadcrumbs={(card) => (
            <DataStudioMetricBreadcrumbs card={card} />
          )}
        />
      )}
      <DefinitionVariantBar withDimensionVariants />
    </>
  );
}
