import type { SuggestionRow, VisibleGroup } from "../types";

import type { SuggestionHeader, SuggestionListRow } from "./types";

const getHeaderRows = <T>(group: VisibleGroup<T>): SuggestionHeader[] =>
  group.header
    ? [
        {
          type: "header",
          key: group.key,
          label: group.header.label,
          icon: group.header.icon,
          isCollapsed: group.isCollapsed,
        },
      ]
    : [];

const getGroupRows = <T>(
  group: VisibleGroup<T>,
): (SuggestionHeader | SuggestionRow<T>)[] => [
  ...getHeaderRows(group),
  ...group.rows,
];

export const getListRows = <T>(
  groups: readonly VisibleGroup<T>[],
): SuggestionListRow<T>[] =>
  groups
    .map((group) => ({
      rows: getGroupRows(group),
      isOpenWithHeader: Boolean(group.header) && !group.isCollapsed,
    }))
    .filter(({ rows }) => rows.length > 0)
    .flatMap(({ rows, isOpenWithHeader }, groupIndex) =>
      rows.map((row, index) => ({
        row,
        isGroupStart: index === 0,
        isGroupEnd: index === rows.length - 1,
        hasDivider: groupIndex > 0 && index === 0,
        isAfterOption: index > 0 && rows[index - 1].type !== "label",
        isOpenWithHeader,
      })),
    );
