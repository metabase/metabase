/* eslint-disable @typescript-eslint/no-unsafe-return -- FIXME: any-typed values */
import { useCallback, useEffect, useMemo } from "react";

import {
  useMetadataProvider,
  useQuestionFromOptsBuilder,
} from "metabase/metadata-store";
import { useDispatch } from "metabase/redux";
import { fetchTableMetadata } from "metabase/redux/tables";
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
  const dispatch = useDispatch();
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

  useEffect(() => {
    dispatch(fetchTableMetadata({ id: tableId }));
  }, [dispatch, tableId]);

  const tableQuestion = useMemo(() => {
    if (queryParam != null) {
      const query = Lib.fromJsQuery(metadataProvider, queryParam);
      if (Lib.primarySourceTableId(query) === tableId) {
        return buildQuestion({ dataset_query: Lib.toJsQuery(query) });
      }
    }

    if (table != null) {
      const query = Lib.queryFromTableOrCardMetadata(metadataProvider, table);
      return buildQuestion({ dataset_query: Lib.toJsQuery(query) });
    }
  }, [tableId, table, queryParam, buildQuestion, metadataProvider]);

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

  const tableQuery = useMemo(() => {
    if (tableQuestion) {
      return {
        ...Lib.toJsQuery(tableQuestion.query()),
        // edits go to the table itself, so its own rows have to be shown
        middleware: { "skip-transform-table-remapping?": true },
      };
    }
  }, [tableQuestion]);

  return {
    tableQuestion,
    tableQuery,
    handleTableQuestionChange,
  };
};

function serializeQueryToUrl(query: OpaqueDatasetQuery) {
  return utf8_to_b64url(JSON.stringify(query));
}

function deserializeQueryFromUrl(query: string): OpaqueDatasetQuery {
  return JSON.parse(b64url_to_utf8(query));
}
