/* eslint-disable @typescript-eslint/no-unsafe-return -- FIXME: any-typed values */
import { useCallback, useMemo } from "react";

import { useGetTableQuery, useGetTableQueryMetadataQuery } from "metabase/api";
import {
  useMetadataProvider,
  useQuestionFromOptsBuilder,
} from "metabase/metadata-store";
import {
  type RequiredFilterState,
  withRequiredFilterDefault,
} from "metabase/querying/required-filter";
import type { Location } from "metabase/router";
import { useNavigate } from "metabase/router";
import { b64url_to_utf8, utf8_to_b64url } from "metabase/utils/encoding";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";
import type {
  DatabaseId,
  OpaqueDatasetQuery,
  TableId,
} from "metabase-types/api";

type UseAdHocTableQueryOpts = {
  tableId: TableId;
  databaseId: DatabaseId;
  location: Location;
};

export const useAdHocTableQuery = ({
  tableId,
  databaseId,
  location,
}: UseAdHocTableQueryOpts) => {
  const buildQuestion = useQuestionFromOptsBuilder();
  const navigate = useNavigate();

  const queryParam = useMemo(() => {
    const query = new URLSearchParams(location.search).get("query");
    return query ? deserializeQueryFromUrl(query) : null;
  }, [location.search]);

  const metadataProvider = useMetadataProvider(databaseId);
  const { isLoading, metadataError, refetchMetadata } =
    useTableMetadataStatus(tableId);

  const resolvedTableQuery = useMemo(() => {
    if (isLoading || metadataError !== undefined) {
      return undefined;
    }

    return resolveTableQuery(metadataProvider, tableId, queryParam);
  }, [isLoading, metadataError, tableId, queryParam, metadataProvider]);

  const tableQuestion = useMemo(
    () =>
      resolvedTableQuery !== undefined
        ? buildQuestion({
            dataset_query: Lib.toJsQuery(resolvedTableQuery.query),
          })
        : undefined,
    [resolvedTableQuery, buildQuestion],
  );

  const handleTableQuestionChange = useCallback(
    (newQuestion: Question) => {
      const newQuery = newQuestion.query();
      const newFilters = Lib.filters(newQuery, 0);
      const newOrderBys = Lib.orderBys(newQuery, 0);

      // don't set the query string param if there are no filters or sorting
      if (newFilters.length > 0 || newOrderBys.length > 0) {
        const searchParams = new URLSearchParams();
        searchParams.set("query", serializeQueryToUrl(Lib.toJsQuery(newQuery)));
        navigate(`${window.location.pathname}?${searchParams.toString()}`);
      } else {
        navigate(window.location.pathname);
      }
    },
    [navigate],
  );

  const requiredFilter: RequiredFilterState | undefined = useMemo(() => {
    if (resolvedTableQuery === undefined) {
      return undefined;
    }
    return {
      isEnforced: true,
      violation:
        resolvedTableQuery.type === "needs-value"
          ? resolvedTableQuery.violation
          : null,
    };
  }, [resolvedTableQuery]);

  // A query with no required filter is not sent: its Table's rule has no default value.
  const tableQuery =
    resolvedTableQuery?.type === "query"
      ? tableQuestion?.card().dataset_query
      : undefined;

  return {
    isLoading,
    metadataError,
    refetchMetadata,
    tableQuestion,
    tableQuery,
    requiredFilter,
    handleTableQuestionChange,
  };
};

function useTableMetadataStatus(tableId: TableId) {
  // Always fetch query_metadata so filter/sort pickers have fields on cold load;
  // only Tables with a required filter wait on or surface errors from it.
  const {
    data: tableInfo,
    error: tableError,
    isFetching: isTableFetching,
    refetch: refetchTable,
  } = useGetTableQuery({ id: tableId });
  const hasRequiredFilter = tableInfo?.required_filter_field_id != null;
  const {
    error: tableMetadataError,
    isFetching: isTableMetadataFetching,
    refetch: refetchTableMetadata,
  } = useGetTableQueryMetadataQuery({ id: tableId });

  const isLoading =
    isTableFetching || (hasRequiredFilter && isTableMetadataFetching);
  const metadataError =
    (isTableFetching ? undefined : tableError) ??
    (hasRequiredFilter && !isTableMetadataFetching
      ? tableMetadataError
      : undefined);

  const refetchMetadata = useCallback(() => {
    if (tableError !== undefined) {
      void refetchTable();
    } else if (hasRequiredFilter && tableMetadataError !== undefined) {
      void refetchTableMetadata();
    }
  }, [
    tableError,
    hasRequiredFilter,
    tableMetadataError,
    refetchTable,
    refetchTableMetadata,
  ]);

  return {
    isLoading,
    metadataError,
    refetchMetadata,
  };
}

function resolveTableQuery(
  metadataProvider: Lib.MetadataProvider,
  tableId: TableId,
  queryParam: OpaqueDatasetQuery | null,
) {
  if (queryParam != null) {
    const query = Lib.fromJsQuery(metadataProvider, queryParam);
    if (Lib.primarySourceTableId(query) === tableId) {
      // A query from the URL that already filters on the required field gets no default.
      return withRequiredFilterDefault(query);
    }
  }

  const table = Lib.tableOrCardMetadata(metadataProvider, tableId);
  if (table != null) {
    return withRequiredFilterDefault(
      Lib.queryFromTableOrCardMetadata(metadataProvider, table),
    );
  }

  return undefined;
}

function serializeQueryToUrl(query: OpaqueDatasetQuery) {
  return utf8_to_b64url(JSON.stringify(query));
}

function deserializeQueryFromUrl(query: string): OpaqueDatasetQuery {
  return JSON.parse(b64url_to_utf8(query));
}
