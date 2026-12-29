import type { DraftPick } from "../../editor";
import { BOOL_OP_TEXT, type BoolOpToken } from "../../model";
import type { ColumnGroup, ColumnItem, FilterColumn } from "../../types";

import { findExact, findMatches } from "./SuggestionList/search";
import type {
  SuggestionGroup,
  SuggestionItem,
  SuggestionLabel,
  SuggestionRow,
} from "./SuggestionList/utils";

const getItemLabel = <F>(item: ColumnItem<F>) =>
  item.type === "column" ? (item.label ?? item.column.label) : item.label;

const getItemIcon = <F>(item: ColumnItem<F>) =>
  item.type === "column" ? item.column.icon : item.icon;

const isCurrentColumn = <F>(item: ColumnItem<F>, current?: FilterColumn) =>
  item.type === "column" && item.column.key === current?.key;

const toItemRow = <F>(
  key: string,
  item: ColumnItem<F>,
  current?: FilterColumn,
): SuggestionItem<DraftPick<F>> => {
  return {
    type: "item",
    key,
    label: getItemLabel(item),
    icon: getItemIcon(item),
    isActive: isCurrentColumn(item, current),
    value: item,
  };
};

const toColumnGroup = <F>(
  group: ColumnGroup<F>,
  groupIndex: number,
  query: string,
  isFuzzy: boolean,
  current?: FilterColumn,
): SuggestionGroup<DraftPick<F>> | null => {
  const key = `group:${groupIndex}`;
  const rows = group.sections.flatMap(
    (section, sectionIndex): SuggestionRow<DraftPick<F>>[] => {
      const sectionKey = `${key}:${sectionIndex}`;
      const items = findMatches(
        section.items.map((item, itemIndex) => ({ item, itemIndex })),
        ({ item }) => [getItemLabel(item)],
        query,
        { isFuzzy },
      ).map(({ item, itemIndex }) =>
        toItemRow(`${sectionKey}:${itemIndex}`, item, current),
      );
      const labels: SuggestionLabel[] = section.label
        ? [{ type: "label", key: sectionKey, label: section.label }]
        : [];
      return items.length > 0 ? [...labels, ...items] : [];
    },
  );
  return rows.length > 0 ? { key, header: group.header, rows } : null;
};

const toBoolOpGroup = <F>(
  boolOp: BoolOpToken["type"],
): SuggestionGroup<DraftPick<F>> => ({
  key: "bool-op",
  rows: [
    {
      type: "item",
      key: `bool-op:${boolOp}`,
      label: boolOp.toUpperCase(),
      value: { type: "boolOp", boolOp },
    },
  ],
});

const BOOL_OPS: BoolOpToken["type"][] = ["and", "or"];

const getTypedBoolOp = (query: string) => {
  const text = query.trim().toLowerCase();
  return BOOL_OPS.find((boolOp) => BOOL_OP_TEXT[boolOp] === text) ?? null;
};

const getAllItems = <F>(groups: readonly ColumnGroup<F>[]) =>
  groups.flatMap((group) => group.sections.flatMap(({ items }) => items));

const findExactColumn = <F>(groups: readonly ColumnGroup<F>[], query: string) =>
  findExact(getAllItems(groups), (item) => getItemLabel(item), query);

// Typos and abbreviations are a fallback: with them next to direct matches,
// the first row, which Enter and Tab pick, could be a loose match in an
// earlier group.
const hasDirectMatch = <F>(groups: readonly ColumnGroup<F>[], query: string) =>
  findMatches(getAllItems(groups), (item) => [getItemLabel(item)], query)
    .length > 0;

export const getColumnSuggestions = <F>(
  groups: readonly ColumnGroup<F>[],
  query: string,
  current?: FilterColumn,
) => {
  const boolOp = getTypedBoolOp(query);
  const isFuzzy = !hasDirectMatch(groups, query);
  return {
    step: "column" as const,
    groups: [
      ...(boolOp ? [toBoolOpGroup<F>(boolOp)] : []),
      ...groups
        .map((group, groupIndex) =>
          toColumnGroup(group, groupIndex, query, isFuzzy, current),
        )
        .filter((group) => group !== null),
    ],
    exact: boolOp ? null : findExactColumn(groups, query),
  };
};
