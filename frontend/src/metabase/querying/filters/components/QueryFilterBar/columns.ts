import { t } from "ttag";

import { getColumnGroupIcon } from "metabase/common/utils/column-groups";
import { getColumnIcon } from "metabase/common/utils/columns";
import type { ColumnGroup, FilterColumn } from "metabase/filter-bar";
import * as Lib from "metabase-lib";

import { getFilterColumnGroups } from "../FilterPicker/FilterColumnPicker";

import { toFilterClause } from "./query-to-trees";

export const CUSTOM_EXPRESSION_EDITOR_KEY = "custom-expression";
export const FILTER_PICKER_EDITOR_KEY = "filter-picker";

export const toFilterColumn = (
  column: Lib.ColumnMetadata,
  label: string,
): FilterColumn => ({
  value: column,
  label,
  icon: getColumnIcon(column),
});

export const getColumnGroups = (
  query: Lib.Query,
  stageIndex: number,
): ColumnGroup<Lib.FilterClause>[] => [
  ...getFilterColumnGroups(
    query,
    Lib.stageIndexes(query).filter((index) => index >= stageIndex),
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
              column: toFilterColumn(column, longDisplayName),
              label: displayName,
              targetTree: stageIndex,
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
