import { t } from "ttag";

import { getColumnGroupIcon } from "metabase/common/utils/column-groups";
import { getColumnIcon } from "metabase/common/utils/columns";
import type { ColumnGroup, FilterColumn } from "metabase/filter-bar";
import * as Lib from "metabase-lib";

import { getFilterColumnGroups } from "../FilterPicker/FilterColumnPicker";

import { getOperators } from "./operators";
import { toFilterClause } from "./query-to-trees";

export const CUSTOM_EXPRESSION_EDITOR_KEY = "custom-expression";
export const FILTER_PICKER_EDITOR_KEY = "filter-picker";

export const toFilterColumn = (
  query: Lib.Query,
  stageIndex: number,
  column: Lib.ColumnMetadata,
  label: string,
): FilterColumn => ({
  // `Lib.columnUniqueKey` repeats for implicitly joined and later-stage columns.
  // Refs by name repeat across stages, hence the stage index.
  key: `${stageIndex}:${JSON.stringify(Lib.legacyRef(query, stageIndex, column))}`,
  value: column,
  label,
  icon: getColumnIcon(column),
  editor:
    getOperators(column).length === 0 ? FILTER_PICKER_EDITOR_KEY : undefined,
});

export const getColumnGroups = (
  query: Lib.Query,
  stageIndexes: number[],
  fromStageIndex: number,
): ColumnGroup<Lib.FilterClause>[] => [
  ...getFilterColumnGroups(
    query,
    stageIndexes.filter((stageIndex) => stageIndex >= fromStageIndex),
  ).map(
    ({
      name,
      groupInfo,
      stageIndex,
      segmentItems,
      columnItems,
    }): ColumnGroup<Lib.FilterClause> => ({
      header: { label: name, icon: getColumnGroupIcon(groupInfo) },
      sections: [
        {
          items: segmentItems.map(({ segment, displayName }) => ({
            type: "filter",
            filter: toFilterClause(query, stageIndex, segment),
            label: displayName,
            icon: "segment",
          })),
        },
        {
          items: columnItems.map(
            ({ column, displayName, longDisplayName }) => ({
              type: "column",
              column: toFilterColumn(
                query,
                stageIndex,
                column,
                longDisplayName,
              ),
              label: displayName,
              targetTree: stageIndexes.indexOf(stageIndex),
            }),
          ),
        },
      ],
    }),
  ),
  {
    sections: [
      {
        items: [
          {
            type: "externalEditor",
            editor: CUSTOM_EXPRESSION_EDITOR_KEY,
            label: t`Custom expression`,
            icon: "function",
          },
        ],
      },
    ],
  },
];
