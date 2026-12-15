import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { PaneHeader } from "metabase/common/data-studio/components/PaneHeader";
import {
  MeasureCreateStyleContext,
  NEW_METRIC_VARIANTS,
  V5Context,
  V6Context,
  V7Context,
  isV5OrLater,
  isV6OrLater,
  isV7OrLater,
  measureCreateStyleOf,
  setNewMetricVariant,
  useNewMetricVariant,
} from "metabase/common/metrics/definition-prototype";
import { NewMetricPage } from "metabase/metrics/pages/NewMetricPage";
import { DefinitionVariantBar } from "metabase/prototypes/metrics/definition_variants/DefinitionVariantBar";
import { useChosenExample } from "metabase/prototypes/metrics/definition_variants/exampleChoice";
import { FiltersInPillNewMetric } from "metabase/prototypes/metrics/pill_filters_v3/MetricEditorPrototype";
import { useNavigate } from "metabase/router";
import * as Urls from "metabase/urls";

import { dataStudioMetricUrls } from "../../urls";

const EXAMPLE_SCOPE = "new";

export function DataStudioNewMetricPage() {
  const variant = useNewMetricVariant();
  const navigate = useNavigate();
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
                  hasDimensionsStep={variant === "v7"}
                  onCancel={() => navigate(-1)}
                  renderHeader={(actions, nameInput) => (
                    <PaneHeader
                      showAppSwitcher
                      icon="metric"
                      title={nameInput}
                      breadcrumbs={breadcrumbs}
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
      />
    </>
  );
}
