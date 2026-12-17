import { t } from "ttag";

import { skipToken, useGetCollectionQuery } from "metabase/api";
import { Link } from "metabase/common/components/Link";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { PaneHeader } from "metabase/common/data-studio/components/PaneHeader";
import {
  MeasureCreateStyleContext,
  NEW_METRIC_VARIANTS,
  type NewMetricVariant,
  V5Context,
  V6Context,
  V7Context,
  isV5OrLater,
  isV6OrLater,
  isV7OrLater,
  measureCreateStyleOf,
  setDefinitionVariant,
  setNewMetricVariant,
  useNewMetricVariant,
} from "metabase/common/metrics/definition-prototype";
import { NewMetricPage } from "metabase/metrics/pages/NewMetricPage";
import { DefinitionVariantBar } from "metabase/prototypes/metrics/definition_variants/DefinitionVariantBar";
import { useChosenExample } from "metabase/prototypes/metrics/definition_variants/exampleChoice";
import { FiltersInPillNewMetric } from "metabase/prototypes/metrics/pill_filters_v3/MetricEditorPrototype";
import type { DimensionsLayout } from "metabase/prototypes/metrics/pill_filters_v3/NewMetricSteps";
import { useLocation, useNavigate } from "metabase/router";
import * as Urls from "metabase/urls";

import { dataStudioMetricUrls } from "../../urls";

const EXAMPLE_SCOPE = "new";

/** The variants that map the dimensions while creating the metric. */
const DIMENSIONS_LAYOUTS: Partial<Record<NewMetricVariant, DimensionsLayout>> =
  {
    v7: "step",
    "v7-one-page": "below",
    "v7-tabs": "tabs",
    "v7-step-title": "titled-step",
    "v7-bottom-bar": "bottom-bar",
  };

export function DataStudioNewMetricPage() {
  const variant = useNewMetricVariant();
  const navigate = useNavigate();
  const { search } = useLocation();
  const collectionId = Urls.extractCollectionId(
    new URLSearchParams(search).get("collectionId") ?? undefined,
  );
  const { data: collection } = useGetCollectionQuery(
    collectionId ? { id: collectionId } : skipToken,
  );
  const [exampleId] = useChosenExample(
    variant === "current" ? "filters-in-pill" : variant,
    EXAMPLE_SCOPE,
  );

  const breadcrumbs = (
    <DataStudioBreadcrumbs>
      <Link to={Urls.dataStudioLibrary()}>{t`Semantic layer`}</Link>
      {t`New Metric`}
    </DataStudioBreadcrumbs>
  );

  return (
    <>
      {variant === "current" ? (
        <NewMetricPage
          urls={dataStudioMetricUrls}
          showAppSwitcher
          triggeredFrom="data_studio"
          renderBreadcrumbs={() => breadcrumbs}
        />
      ) : (
        <V5Context.Provider value={isV5OrLater(variant)}>
          <V6Context.Provider value={isV6OrLater(variant)}>
            <V7Context.Provider value={isV7OrLater(variant)}>
              <MeasureCreateStyleContext.Provider
                value={measureCreateStyleOf(variant)}
              >
                <FiltersInPillNewMetric
                  key={`${variant}:${exampleId ?? ""}`}
                  exampleId={exampleId}
                  sessionKey={`new-metric:${variant}:${exampleId ?? ""}`}
                  dimensionsLayout={DIMENSIONS_LAYOUTS[variant]}
                  collection={{
                    id: collectionId ?? null,
                    name: collection?.name ?? t`Our analytics`,
                  }}
                  onCancel={() => navigate(-1)}
                  onCreated={(cardId) => {
                    setDefinitionVariant("v7");
                    navigate(dataStudioMetricUrls.query(cardId));
                  }}
                  renderHeader={(actions, nameInput, tabs) => (
                    <PaneHeader
                      showAppSwitcher
                      icon="metric"
                      title={nameInput}
                      breadcrumbs={breadcrumbs}
                      tabs={tabs}
                      actions={actions}
                    />
                  )}
                />
              </MeasureCreateStyleContext.Provider>
            </V7Context.Provider>
          </V6Context.Provider>
        </V5Context.Provider>
      )}
      <DefinitionVariantBar
        options={NEW_METRIC_VARIANTS}
        value={variant}
        onChange={(value) =>
          setNewMetricVariant(
            NEW_METRIC_VARIANTS.find((option) => option.value === value)
              ?.value ?? "filters-in-pill",
          )
        }
        exampleScope={EXAMPLE_SCOPE}
        emptyLabel="Blank"
        isRaised={variant === "v7-bottom-bar"}
      />
    </>
  );
}
