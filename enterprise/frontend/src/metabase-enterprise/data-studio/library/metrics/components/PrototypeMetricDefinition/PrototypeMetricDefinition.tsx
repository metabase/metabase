import type { ReactNode } from "react";

import {
  CreateBesideChartContext,
  type DefinitionVariant,
  MeasureCreateStyleContext,
  NotebookPickerContext,
  V5Context,
  V6Context,
  V7Context,
  isBesideChartVariant,
  isNotebookPickerVariant,
  isTabReworkVariant,
  isV5OrLater,
  isV6OrLater,
  isV7OrLater,
  isV8Variant,
  measureCreateStyleOf,
} from "metabase/common/metrics/definition-prototype";
import type { MetricPageParams } from "metabase/common/metrics/types";
import { MetricPageCard } from "metabase/metrics/components/MetricPageCard";
import { MetricPageShell } from "metabase/metrics/components/MetricPageShell";
import { DescriptionSection } from "metabase/metrics/pages/MetricAboutPage/MetricAbout";
import {
  definitionSessionKey,
  useChosenExample,
} from "metabase/prototypes/metrics/definition_variants/exampleChoice";
import { ExtendedMappingDefinition } from "metabase/prototypes/metrics/extended_mapping/MetricCreationPrototype";
import { FiltersInPillDefinition } from "metabase/prototypes/metrics/pill_filters_v3/MetricEditorPrototype";
import { useParams } from "metabase/router";

import { dataStudioMetricUrls } from "../../urls";
import { DataStudioMetricBreadcrumbs } from "../DataStudioMetricBreadcrumbs";

type PrototypeVariant = Exclude<DefinitionVariant, "current">;

/**
 * A metric's Definition or Dimensions tab as one of the definition
 * prototypes, under the real metric header. Nothing is saved to the backend.
 */
export function PrototypeMetricDefinition({
  variant,
  tab,
}: {
  variant: PrototypeVariant;
  tab: "Definition" | "Dimensions";
}) {
  const { cardId } = useParams<MetricPageParams>();
  const [exampleId] = useChosenExample(variant, cardId ?? "");

  return (
    <MetricPageCard cardId={cardId}>
      {(card) => {
        const sessionKey = definitionSessionKey(variant, card.id, exampleId);
        const renderHeader = (actions: ReactNode) => (
          <MetricPageShell
            card={card}
            urls={dataStudioMetricUrls}
            actions={actions}
            renderBreadcrumbs={(metric) => (
              <DataStudioMetricBreadcrumbs card={metric} />
            )}
            showAppSwitcher
            showDataStudioLink={false}
          />
        );
        return variant === "extended-mapping" ? (
          <ExtendedMappingDefinition
            card={card}
            exampleId={exampleId}
            sessionKey={sessionKey}
            renderHeader={renderHeader}
          />
        ) : (
          <V5Context.Provider value={isV5OrLater(variant)}>
            <V6Context.Provider value={isV6OrLater(variant)}>
              <V7Context.Provider value={isV7OrLater(variant)}>
                <MeasureCreateStyleContext.Provider
                  value={measureCreateStyleOf(variant)}
                >
                  <NotebookPickerContext.Provider
                    value={isNotebookPickerVariant(variant)}
                  >
                    <CreateBesideChartContext.Provider
                      value={isBesideChartVariant(variant)}
                    >
                      <FiltersInPillDefinition
                        card={card}
                        exampleId={exampleId}
                        sessionKey={sessionKey}
                        tab={tab}
                        renderHeader={renderHeader}
                        sidebar={
                          isTabReworkVariant(variant)
                            ? (sourceTables) => (
                                <DescriptionSection
                                  card={card}
                                  urls={dataStudioMetricUrls}
                                  sourceTables={sourceTables}
                                  isCompact
                                  withAboutTitle={isV8Variant(variant)}
                                />
                              )
                            : undefined
                        }
                      />
                    </CreateBesideChartContext.Provider>
                  </NotebookPickerContext.Provider>
                </MeasureCreateStyleContext.Provider>
              </V7Context.Provider>
            </V6Context.Provider>
          </V5Context.Provider>
        );
      }}
    </MetricPageCard>
  );
}
