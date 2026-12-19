import { useMemo } from "react";

import { skipToken } from "metabase/api/api";
import { useGetAdhocQueryQuery } from "metabase/api/dataset";
import { useMetadataProvider } from "metabase/metadata-store";
import {
  extractRemappedColumns,
  getComputedSettingsForSeries,
} from "metabase/viz-core";
import * as Lib from "metabase-lib";
import type { Card, SegmentId, Table } from "metabase-types/api";

export const ROW_LIMIT = 2000;

export type RowSort = {
  columnName: string;
  direction: "asc" | "desc";
};

// PROTOTYPE: a table has no card, and the List visualization reads its
// settings from one.
const LIST_CARD = { display: "list", visualization_settings: {} } as Card;

/** The table's own columns, without the ones reachable through a foreign key. */
function isOwnColumn(query: Lib.Query, column: Lib.ColumnMetadata) {
  const info = Lib.displayInfo(query, -1, column);
  return !info.isFromJoin && !info.isImplicitlyJoinable;
}

/**
 * A filter that matches the text in any column: "contains" on text columns,
 * and "=" on number columns when the text is a number. Null when no column of
 * the table can match the text.
 */
function getSearchFilter(query: Lib.Query, searchText: string) {
  const number = Number(searchText);
  const isNumber = Number.isFinite(number);

  const clauses: Lib.ExpressionClause[] = [];
  for (const column of Lib.filterableColumns(query, -1)) {
    if (!isOwnColumn(query, column)) {
      continue;
    }
    if (Lib.isStringOrStringLike(column)) {
      clauses.push(
        Lib.stringFilterClause({
          operator: "contains",
          column,
          values: [searchText],
          options: { caseSensitive: false },
        }),
      );
    } else if (isNumber && Lib.isNumeric(column)) {
      clauses.push(
        Lib.numberFilterClause({ operator: "=", column, values: [number] }),
      );
    }
  }

  if (clauses.length === 0) {
    return null;
  }
  return clauses.length === 1
    ? clauses[0]
    : Lib.expressionClause("or", clauses);
}

function getRowsQuery(
  metadataProvider: Lib.MetadataProvider,
  table: Table,
  searchText: string,
  sort: RowSort | null,
  segmentId: SegmentId | null,
  baseQuery: Lib.Query | null,
) {
  const tableMetadata = Lib.tableMetadata(metadataProvider, table.id);
  if (tableMetadata == null) {
    return { query: undefined, filteredQuery: undefined, canMatch: true };
  }

  let query =
    baseQuery ??
    Lib.queryFromTableOrCardMetadata(metadataProvider, tableMetadata);

  if (segmentId != null) {
    const segment = Lib.segmentMetadata(query, segmentId);
    if (segment != null) {
      query = Lib.filter(query, -1, segment);
    }
  }

  if (searchText.length > 0) {
    const filter = getSearchFilter(query, searchText);
    if (filter == null) {
      return { query: undefined, filteredQuery: undefined, canMatch: false };
    }
    query = Lib.filter(query, -1, filter);
  }
  const filteredQuery = query;

  if (sort != null) {
    const column = Lib.orderableColumns(query, -1).find(
      (column) =>
        isOwnColumn(query, column) &&
        Lib.displayInfo(query, -1, column).name === sort.columnName,
    );
    if (column != null) {
      query = Lib.orderBy(query, -1, column, sort.direction);
    }
  }

  return {
    query: Lib.limit(query, -1, ROW_LIMIT),
    filteredQuery,
    canMatch: true,
  };
}

type RowsOptions = {
  segmentId?: SegmentId | null;
  /**
   * The table's query with filters already on it. The segment, the search and
   * the sort go on top. The plain table when it is left out.
   */
  baseQuery?: Lib.Query | null;
  /** Every column, in the table's order, instead of the List defaults. */
  showAllColumns?: boolean;
  /** The icon at the start of each row. */
  showIcon?: boolean;
};

/**
 * The first rows of a table, with the settings the List visualization needs.
 * The search runs in the database, so it covers every row of the table and
 * not only the ones loaded.
 */
export function usePublishedTableRows(
  table: Table,
  searchText: string,
  sort: RowSort | null,
  {
    segmentId = null,
    baseQuery = null,
    showAllColumns = false,
    showIcon = true,
  }: RowsOptions = {},
) {
  const metadataProvider = useMetadataProvider(table.db_id);
  const term = searchText.trim();

  const { jsQuery, filteredQuery, canMatch } = useMemo(() => {
    const { query, filteredQuery, canMatch } = getRowsQuery(
      metadataProvider,
      table,
      term,
      sort,
      segmentId,
      baseQuery,
    );
    return {
      jsQuery: query ? Lib.toJsQuery(query) : undefined,
      filteredQuery,
      canMatch,
    };
  }, [metadataProvider, table, term, sort, segmentId, baseQuery]);

  const {
    data: dataset,
    isFetching,
    error,
    refetch,
  } = useGetAdhocQueryQuery(jsQuery ?? skipToken);

  const data = useMemo(
    () => (dataset?.data ? extractRemappedColumns(dataset.data) : undefined),
    [dataset],
  );

  const settings = useMemo(() => {
    if (!data) {
      return {};
    }
    // Exactly the table's column order when all of them show: the first
    // column takes the title's place, and the rest follow it.
    const [left, ...right] = data.cols.map((column) => column.name);
    const card = {
      ...LIST_CARD,
      visualization_settings: {
        ...(showAllColumns && { "list.columns": { left: [left], right } }),
        "list.entity_icon_enabled": showIcon,
      },
    };
    return getComputedSettingsForSeries([{ card, data }]);
  }, [data, showAllColumns, showIcon]);

  return {
    data,
    settings,
    // The query and its raw result, for a visualization other than the List.
    jsQuery,
    // The table with every filter on it (base query, segment, search), before
    // the sort and the row limit.
    filteredQuery,
    dataset,
    isFetching,
    canMatch,
    error: error ?? dataset?.error,
    refetch,
  };
}
