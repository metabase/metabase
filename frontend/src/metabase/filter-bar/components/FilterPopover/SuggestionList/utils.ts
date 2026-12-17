import type {
  SuggestionGroup,
  SuggestionItem,
  SuggestionOption,
  SuggestionRow,
  VisibleGroup,
} from "./types";

const isItem = <T>(row: SuggestionRow<T>): row is SuggestionItem<T> =>
  row.type === "item";

export const getVisibleGroups = <T>(
  groups: readonly SuggestionGroup<T>[],
  collapsedKeys: ReadonlySet<string>,
  query: string,
): VisibleGroup<T>[] => {
  const isSearching = query.trim() !== "";
  return groups.map((group) => {
    const isCollapsed =
      Boolean(group.header) && !isSearching && collapsedKeys.has(group.key);
    return { ...group, isCollapsed, rows: isCollapsed ? [] : group.rows };
  });
};

const getHeaderOptions = <T>(group: VisibleGroup<T>): SuggestionOption<T>[] =>
  group.header ? [{ type: "header", key: group.key }] : [];

export const getOptions = <T>(
  groups: readonly VisibleGroup<T>[],
): SuggestionOption<T>[] =>
  groups.flatMap((group) => [
    ...getHeaderOptions(group),
    ...group.rows.filter(isItem),
  ]);
