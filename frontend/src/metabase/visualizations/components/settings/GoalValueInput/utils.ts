import * as Lib from "metabase-lib";
import { isAggregationReference } from "metabase-lib/v1/references";
import { isNumeric } from "metabase-lib/v1/types/utils/isa";
import type { Card, DatasetColumn, Field } from "metabase-types/api";

import type { ColumnOption } from "./types";

const STAGE_INDEX = -1;

export function getCardGoalColumnOptions(
  card: Card,
  metadataProvider: Lib.MetadataProvider,
): ColumnOption[] {
  if (card.type === "metric") {
    // the BE removes a metric's breakouts before it runs the goal query
    return getNumericColumnOptions(
      (card.result_metadata ?? []).filter((column) =>
        isAggregationReference(column.field_ref),
      ),
    );
  }

  const cardMetadata = Lib.cardMetadata(metadataProvider, card.id);
  if (cardMetadata == null) {
    return [];
  }
  const query = Lib.queryFromTableOrCardMetadata(
    metadataProvider,
    cardMetadata,
  );

  return Lib.returnedColumns(query, STAGE_INDEX)
    .filter(Lib.isNumeric)
    .map((column) => {
      const { name, displayName } = Lib.displayInfo(query, STAGE_INDEX, column);
      return { name, label: displayName };
    });
}

export function getNumericColumnOptions(
  columns: DatasetColumn[] | Field[],
): ColumnOption[] {
  return columns.filter(isNumeric).map((column) => ({
    name: column.name,
    label: column.display_name || column.name,
  }));
}
