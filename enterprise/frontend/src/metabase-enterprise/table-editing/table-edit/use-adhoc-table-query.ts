/* eslint-disable @typescript-eslint/no-unsafe-return -- FIXME: any-typed values */
import { useCallback, useMemo } from "react";

import { useGetTableQuery, useGetTableQueryMetadataQuery } from "metabase/api";
import {
  useMetadataProvider,
  useQuestionFromOptsBuilder,
} from "metabase/metadata-store";
import {
  getRequiredFilterState,
  withRequiredFilterDefault,
} from "metabase/querying/required-filter";
import type { Location } from "metabase/router";
import { useNavigate } from "metabase/router";
import { b64url_to_utf8, utf8_to_b64url } from "metabase/utils/encoding";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";
import type { OpaqueDatasetQuery } from "metabase-types/api";

type UseAdHocTableQueryProps = {
  tableId: number;
  databaseId: number;
  location: Location;
};

export const useAdHocTableQuery = ({
  tableId,
  databaseId,
  location,
}: UseAdHocTableQueryProps) => {
  const buildQuestion = useQuestionFromOptsBuilder();
  const navigate = useNavigate();

  const queryParam = useMemo(() => {
    const query = new URLSearchParams(location.search).get("query");
    return query ? deserializeQueryFromUrl(query) : null;
  }, [location.search]);

  const metadataProvider = useMetadataProvider(databaseId);
  const table = useMemo(
    () => Lib.tableOrCardMetadata(metadataProvider, tableId),
    [metadataProvider, tableId],
  );

  // Lib finds the rule only once the required field is loaded, so a Table with a rule waits for its fields.
  const { data: tableInfo, isLoading: isTableLoading } = useGetTableQuery({
    id: tableId,
  });
  const { isLoading: isTableMetadataLoading } = useGetTableQueryMetadataQuery({
    id: tableId,
  });
  const isLoading =
    isTableLoading ||
    (tableInfo?.required_filter_field_id != null && isTableMetadataLoading);

  const tableQuestion = useMemo(() => {
    if (isLoading) {
      return;
    }

    if (queryParam != null) {
      const query = Lib.fromJsQuery(metadataProvider, queryParam);
      if (Lib.primarySourceTableId(query) === tableId) {
        // A query from the URL that already filters on the required field gets no default.
        const { query: tableQuery } = withRequiredFilterDefault(query);
        return buildQuestion({ dataset_query: Lib.toJsQuery(tableQuery) });
      }
    }

    if (table != null) {
      const { query } = withRequiredFilterDefault(
        Lib.queryFromTableOrCardMetadata(metadataProvider, table),
      );
      return buildQuestion({ dataset_query: Lib.toJsQuery(query) });
    }
  }, [isLoading, tableId, table, queryParam, buildQuestion, metadataProvider]);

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

  const requiredFilter = useMemo(
    () =>
      tableQuestion ? getRequiredFilterState(tableQuestion, null) : undefined,
    [tableQuestion],
  );

  const tableQuery = useMemo(() => {
    // A query with no required filter is not sent: its Table's rule has no default value.
    if (tableQuestion && !requiredFilter?.violation) {
      return Lib.toJsQuery(tableQuestion.query());
    }
  }, [tableQuestion, requiredFilter]);

  return {
    isLoading,
    tableQuestion,
    tableQuery,
    requiredFilter,
    handleTableQuestionChange,
  };
};

function serializeQueryToUrl(query: OpaqueDatasetQuery) {
  return utf8_to_b64url(JSON.stringify(query));
}

function deserializeQueryFromUrl(query: string): OpaqueDatasetQuery {
  return JSON.parse(b64url_to_utf8(query));
}
