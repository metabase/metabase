import { useMemo } from "react";

import { skipToken, useListTableSummariesQuery } from "metabase/api";
import { PLUGIN_FEATURE_LEVEL_PERMISSIONS } from "metabase/plugins";
import type { ListTableSummariesRequest, UserId } from "metabase-types/api";

import type { NodeKey, RootNode } from "../types";

import type { RollupState, TableListState } from "./types";
import {
  getRollupStates,
  getTableOwner,
  groupTablesByNodeKey,
  needsTableList,
} from "./utils";

const LOADING: TableListState = { status: "loading" };
const UNAVAILABLE: TableListState = { status: "unavailable" };

// The tables the tree itself loads: hidden ones included, and on Enterprise
// only those whose data model the user can edit
function getTableListQuery(): ListTableSummariesRequest {
  const { include_editable_data_model } =
    PLUGIN_FEATURE_LEVEL_PERMISSIONS.dataModelQueryProps;
  return include_editable_data_model
    ? { "include-editable-data-model": true }
    : {};
}

/**
 * The rollup state of every database and schema row of the tree. The tree
 * loads a schema's tables only when the schema is expanded, so the rows that
 * haven't been expanded take their values from one request for every table
 * the user can see. The request is skipped while every row has its tables in
 * the tree, as in search results.
 */
export function useTableRollups(
  tree: RootNode,
  ownerNameById: Map<UserId, string>,
): Map<NodeKey, RollupState> {
  const { data: tables, isError } = useListTableSummariesQuery(
    needsTableList(tree) ? getTableListQuery() : skipToken,
  );

  const list = useMemo((): TableListState => {
    // A failed refetch keeps the tables of the last successful one, which no
    // longer describe the instance, so the error wins over them
    if (isError) {
      return UNAVAILABLE;
    }
    if (!tables) {
      return LOADING;
    }
    return {
      status: "loaded",
      tablesByNodeKey: groupTablesByNodeKey(tables),
    };
  }, [tables, isError]);

  return useMemo(
    () =>
      getRollupStates(tree, list, (table) =>
        getTableOwner(table, ownerNameById),
      ),
    [tree, list, ownerNameById],
  );
}
