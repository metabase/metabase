import { useEffect, useMemo } from "react";
import { useUnmount } from "react-use";
import { t } from "ttag";

import { skipToken } from "metabase/api/api";
import { useGetAdhocQueryQuery } from "metabase/api/dataset";
import {
  useGetTableQueryMetadataQuery,
  useListTableForeignKeysQuery,
} from "metabase/api/table";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper/LoadingAndErrorWrapper";
import { DetailViewPage } from "metabase/detail-view/components";
import {
  filterByPk,
  getRowName,
  getTableQuery,
} from "metabase/detail-view/utils";
import {
  RequiredFilterEmptyState,
  withRequiredFilterDefault,
} from "metabase/querying/required-filter";
import { useDispatch, useSelector } from "metabase/redux";
import { setDetailView } from "metabase/redux/app";
import { useParams } from "metabase/router";
import { getIsNavbarOpen } from "metabase/selectors/app";
import { extractRemappedColumns } from "metabase/viz-core";
import * as Lib from "metabase-lib";

export function TableDetailPage() {
  const { tableId: tableIdParam = "", rowId = "" } = useParams<{
    tableId: string;
    rowId: string;
  }>();
  const tableId = parseInt(tableIdParam, 10);

  const {
    data: table,
    error: tableError,
    isLoading: isTableLoading,
  } = useGetTableQueryMetadataQuery({ id: tableId });
  const { data: tableForeignKeys } = useListTableForeignKeysQuery(tableId);

  const tableQuery = useSelector((state) => getTableQuery(state, table));
  const tableQueryWithDefault = useMemo(
    () => (tableQuery ? withRequiredFilterDefault(tableQuery) : undefined),
    [tableQuery],
  );
  const objectQuery = useMemo(() => {
    return tableQueryWithDefault?.type === "query" && table
      ? filterByPk(tableQueryWithDefault.query, table.fields ?? [], rowId)
      : undefined;
  }, [rowId, table, tableQueryWithDefault]);

  const {
    data: dataset,
    error: queryError,
    isLoading: isQueryLoading,
  } = useGetAdhocQueryQuery(
    objectQuery ? Lib.toJsQuery(objectQuery) : skipToken,
  );

  const error = tableError ?? queryError;
  const isLoading = isTableLoading || isQueryLoading;

  const data = useMemo(() => {
    return dataset ? extractRemappedColumns(dataset.data) : undefined;
  }, [dataset]);

  const columns = useMemo(() => data?.cols ?? [], [data]);
  const row = useMemo(() => (data?.rows ?? [])[0], [data]);
  const rowName = getRowName(columns, row) || rowId;

  const dispatch = useDispatch();
  const isNavBarOpen = useSelector(getIsNavbarOpen);

  useEffect(() => {
    if (table) {
      dispatch(
        setDetailView({ type: "table", rowName, table, collectionId: null }),
      );
    }
  }, [dispatch, rowName, table]);

  useUnmount(() => {
    dispatch(setDetailView(null));
  });

  if (table && tableQueryWithDefault?.type === "needs-value") {
    return (
      <RequiredFilterEmptyState
        query={tableQueryWithDefault.query}
        violation={tableQueryWithDefault.violation}
      />
    );
  }

  if (!table || !dataset || !row || error || isLoading) {
    const rowError = !row && !isLoading ? t`Row not found` : undefined;

    return (
      <LoadingAndErrorWrapper error={error ?? rowError} loading={isLoading} />
    );
  }

  return (
    <DetailViewPage
      columns={columns}
      isNavBarOpen={isNavBarOpen}
      row={row}
      rowId={rowId}
      entityType={table.entity_type}
      tableForeignKeys={tableForeignKeys}
      defaultFilterName={
        tableQueryWithDefault?.type === "query"
          ? tableQueryWithDefault.defaultFilterName
          : null
      }
    />
  );
}
