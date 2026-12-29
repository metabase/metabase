import { memo, useMemo, useRef } from "react";
import { t } from "ttag";

import {
  RTK_CACHE_KEY_PARAM,
  skipToken,
  useGetAdhocQueryQuery,
} from "metabase/api";
import { getErrorMessage } from "metabase/api/utils";
import { EmptyState } from "metabase/common/components/EmptyState";
import { DetailsGroup, Header } from "metabase/detail-view/components";
import { getEntityIcon, getHeaderColumns } from "metabase/detail-view/utils";
import { useMetadataProviderUnfiltered } from "metabase/metadata-store";
import {
  DefaultFilterNote,
  RequiredFilterEmptyState,
  type TableQueryWithRequiredFilter,
  withRequiredFilterDefault,
} from "metabase/querying/required-filter";
import { Box, Repeat, Skeleton, Stack, rem } from "metabase/ui";
import { extractRemappedColumns } from "metabase/viz-core";
import * as Lib from "metabase-lib";
import type {
  DatabaseId,
  DatasetColumn,
  Field,
  FieldId,
  RawSeries,
  RowValues,
  TableId,
} from "metabase-types/api";
import { createMockCard } from "metabase-types/api/mocks";

import { Error } from "./Error";
import { getDataErrorMessage, is403Error } from "./utils";

interface Props {
  databaseId: DatabaseId;
  field: Field;
  fieldId: FieldId;
  tableId: TableId;
}

const ObjectDetailPreviewBase = ({
  databaseId,
  field,
  fieldId,
  tableId,
}: Props) => {
  const { error, isFetching, rawSeries, sampleQuery } = useDataSample({
    databaseId,
    field,
    fieldId,
    tableId,
  });

  const data = rawSeries?.[0]?.data;
  const columns: DatasetColumn[] = useMemo(
    () => data?.cols ?? [],
    [data?.cols],
  );
  const row: RowValues | undefined = data?.rows[0];

  const headerColumns = useMemo(() => getHeaderColumns(columns), [columns]);
  const icon = getEntityIcon(field.table?.entity_type);

  if (sampleQuery?.type === "needs-value") {
    return (
      <RequiredFilterEmptyState
        query={sampleQuery.query}
        violation={sampleQuery.violation}
      />
    );
  }

  if (isFetching) {
    return (
      <Stack data-testid="loading-indicator" gap="sm" p="xl">
        <Repeat times={5}>
          <Skeleton h="2.5rem" />
        </Repeat>
      </Stack>
    );
  }

  if (error) {
    return <Error message={error} />;
  }

  if (!data || !row || columns.length === 0) {
    return (
      <Stack h="100%" justify="center" p="lg">
        <EmptyState title={t`No data to show`} />
      </Stack>
    );
  }

  return (
    <Stack gap={0} p="xl">
      {headerColumns.length > 0 && (
        <Box pb="lg" pt="xxs">
          <Box ml={rem(-8)}>
            <Header columns={columns} icon={icon} row={row} />
          </Box>
        </Box>
      )}

      {columns.length > 0 && (
        <Box pt="xxl">
          <DetailsGroup columns={columns} row={row} responsive />
        </Box>
      )}

      {sampleQuery?.defaultFilterName != null && (
        <Box pt="lg">
          <DefaultFilterNote filterName={sampleQuery.defaultFilterName} />
        </Box>
      )}
    </Stack>
  );
};

function getDataSampleQuery(
  metadataProvider: Lib.MetadataProvider,
  tableId: TableId,
  fieldId: FieldId,
): TableQueryWithRequiredFilter | undefined {
  const table = Lib.tableOrCardMetadata(metadataProvider, tableId);
  const field = Lib.fieldMetadata(metadataProvider, fieldId);
  if (table == null || field == null) {
    return;
  }

  const tableQuery = Lib.queryFromTableOrCardMetadata(metadataProvider, table);
  const withDefault = withRequiredFilterDefault(tableQuery);
  if (withDefault.type === "needs-value") {
    return withDefault;
  }
  const stageIndex = 0;
  return {
    ...withDefault,
    query: Lib.filter(
      withDefault.query,
      stageIndex,
      Lib.defaultFilterClause({
        operator: "not-null",
        column: field,
      }),
    ),
  };
}

function useDataSample({ databaseId, field, fieldId, tableId }: Props) {
  // do not generate a new query when metadata changes
  const metadataProvider = useMetadataProviderUnfiltered(databaseId);
  const metadataProviderRef = useRef(metadataProvider);
  metadataProviderRef.current = metadataProvider;
  const sampleQuery = useMemo(
    () => getDataSampleQuery(metadataProviderRef.current, tableId, fieldId),
    // databaseId is not read above, but it selects the provider held in the ref
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [databaseId, tableId, fieldId],
  );
  const query = sampleQuery?.type === "query" ? sampleQuery.query : undefined;

  const { data, ...rest } = useGetAdhocQueryQuery(
    query
      ? {
          ...Lib.toJsQuery(query),
          ignore_error: true,
          [RTK_CACHE_KEY_PARAM]: field,
        }
      : skipToken,
  );

  const base = {
    ...rest,
    error: rest.error ? getErrorMessage(rest.error) : undefined,
    rawSeries: undefined,
    sampleQuery,
  };

  if (rest?.status === "rejected" && is403Error(rest.error)) {
    return {
      ...base,
      isError: true,
      error: t`Sorry, you don’t have permission to see that.`,
    };
  }

  if (data?.status === "failed") {
    return {
      ...base,
      error: getDataErrorMessage(data),
      isError: true,
      rawSeries: undefined,
    };
  }

  if (data?.data == null || query == null) {
    return base;
  }

  const rawSeries: RawSeries = [
    {
      card: createMockCard({
        dataset_query: Lib.toJsQuery(query),
        display: "object",
        visualization_settings: {},
      }),
      data: extractRemappedColumns(data.data),
    },
  ];

  return {
    ...base,
    error: undefined,
    rawSeries,
  };
}

export const ObjectDetailPreview = memo(ObjectDetailPreviewBase);
