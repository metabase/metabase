import type { ReactNode } from "react";
import { t } from "ttag";

import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import {
  DataModelMeasureBreadcrumbs,
  PublishedTableMeasureBreadcrumbs,
} from "metabase/data-studio/measures/components/MeasureBreadcrumbs";
import { MeasureHeader } from "metabase/data-studio/measures/components/MeasureHeader";
import { useDataModelMeasurePage } from "metabase/data-studio/measures/hooks/use-data-model-measure-page";
import { useMeasureQuery } from "metabase/data-studio/measures/hooks/use-measure-query";
import { usePublishedTableMeasurePage } from "metabase/data-studio/measures/hooks/use-published-table-measure-page";
import type { MeasureTabUrls } from "metabase/data-studio/measures/types";
import { useParams } from "metabase/router";
import { Center } from "metabase/ui";
import * as Urls from "metabase/urls";
import type { Measure } from "metabase-types/api";

import { DataTestList } from "../../components/DataTestList";

type PublishedTableMeasureTestListPageParams = {
  tableId: string;
  measureId: string;
};

export function PublishedTableMeasureTestListPage() {
  const params = useParams<PublishedTableMeasureTestListPageParams>();
  const { isLoading, error, measure, table, tabUrls, onRemove } =
    usePublishedTableMeasurePage(params);

  const isReady = !isLoading && !error && measure && table && tabUrls;

  if (!isReady) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper
          loading={isLoading}
          error={error ?? (isLoading ? undefined : t`Not found.`)}
        />
      </Center>
    );
  }

  return (
    <MeasureTestListPage
      measure={measure}
      tabUrls={tabUrls}
      breadcrumbs={
        <PublishedTableMeasureBreadcrumbs table={table} measure={measure} />
      }
      onRemove={onRemove}
    />
  );
}

type DataModelMeasureTestListPageParams = {
  databaseId: string;
  schemaId: string;
  tableId: string;
  measureId: string;
};

export function DataModelMeasureTestListPage() {
  const params = useParams<DataModelMeasureTestListPageParams>();
  const { isLoading, error, measure, table, tabUrls, onRemove } =
    useDataModelMeasurePage(params);

  const isReady = !isLoading && !error && measure && table && tabUrls;

  if (!isReady) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper
          loading={isLoading}
          error={error ?? (isLoading ? undefined : t`Not found.`)}
        />
      </Center>
    );
  }

  return (
    <MeasureTestListPage
      measure={measure}
      tabUrls={tabUrls}
      breadcrumbs={
        <DataModelMeasureBreadcrumbs table={table} measure={measure} />
      }
      onRemove={onRemove}
    />
  );
}

type MeasureTestListPageProps = {
  readonly measure: Measure;
  readonly tabUrls: MeasureTabUrls;
  readonly breadcrumbs: ReactNode;
  readonly onRemove: () => Promise<void>;
};

function MeasureTestListPage({
  measure,
  tabUrls,
  breadcrumbs,
  onRemove,
}: MeasureTestListPageProps) {
  const { aggregations } = useMeasureQuery(measure.definition);
  const isValid = aggregations.length === 1;

  return (
    <PageContainer data-testid="measure-test-list">
      <MeasureHeader
        measure={measure}
        tabUrls={tabUrls}
        previewUrl={isValid ? Urls.exploreMeasure(measure.id) : undefined}
        onRemove={onRemove}
        breadcrumbs={breadcrumbs}
      />
      <DataTestList testType="measure" subjectId={measure.id} />
    </PageContainer>
  );
}
