import type { OwnerCounts } from "metabase/common/data-studio/utils/owners";
import type { TableDataLayer, TableSummary } from "metabase-types/api";

import type { NodeKey } from "../types";

/** The values of the tables below a database or schema row. */
export interface TablesRollup {
  tableCount: number;
  ownerCounts: OwnerCounts;
  layerCounts: Record<TableDataLayer, number>;
  /** The sum of the reported row counts; `null` when no table reports one */
  rowCount: number | null;
  rowCountTableCount: number;
  publishedCount: number;
}

/**
 * `unavailable` means the tables below the row can't be known: the row hasn't
 * been expanded and the request for the table list failed.
 */
export type RollupState =
  | { status: "loading" }
  | { status: "unavailable" }
  | { status: "loaded"; rollup: TablesRollup };

export type TableListState =
  | { status: "loading" }
  | { status: "unavailable" }
  | { status: "loaded"; tablesByNodeKey: Map<NodeKey, TableSummary[]> };

export type RollupColumn = "owner" | "data-layer" | "rows" | "published";
