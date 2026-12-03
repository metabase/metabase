import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { PaneHeader } from "metabase/common/data-studio/components/PaneHeader";
import {
  NEW_METRIC_VARIANTS,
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
  const [exampleId] = useChosenExample("filters-in-pill", EXAMPLE_SCOPE);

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
        <FiltersInPillNewMetric
          key={exampleId ?? ""}
          exampleId={exampleId}
          sessionKey={`new-metric:${exampleId ?? ""}`}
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
      )}
      <DefinitionVariantBar
        options={NEW_METRIC_VARIANTS}
        value={variant}
        onChange={(value) =>
          setNewMetricVariant(
            value === "current" ? "current" : "filters-in-pill",
          )
        }
        exampleScope={EXAMPLE_SCOPE}
        emptyLabel="Blank"
      />
    </>
  );
}
