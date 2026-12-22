import { trackSimpleEvent } from "metabase/analytics";
import type {
  FilterBarAdapter,
  FilterTree,
  FilterTrees,
} from "metabase/filter-bar";

import { CUSTOM_EXPRESSION_EDITOR_KEY } from "./columns";

export type FilterBarLocation = "question_header" | "notebook";

type FilterKind = "column" | "segment" | "custom_expression";

type FilterEvent =
  | "filter_bar_filter_added"
  | "filter_bar_filter_edited"
  | "filter_bar_filter_removed";

type TrackFilterBarChangeOpts<F> = {
  previousTrees: FilterTrees<F>;
  trees: FilterTrees<F>;
  adapter: FilterBarAdapter<F>;
  location: FilterBarLocation;
};

type FilterItem<F> = { filter: F; treeIndex: number };

type FilterChanges<F> = {
  added: FilterItem<F>[];
  edited: FilterItem<F>[];
  removed: FilterItem<F>[];
  isOrAdded: boolean;
};

const getTreeFilters = <F>(tree: FilterTree<F>): F[] =>
  tree.type === "leaf" ? [tree.filter] : tree.children.flatMap(getTreeFilters);

const getFilterItems = <F>(trees: FilterTrees<F>): FilterItem<F>[] =>
  trees.flatMap((tree, treeIndex) =>
    getTreeFilters(tree).map((filter) => ({ filter, treeIndex })),
  );

const excludeItems = <F>(items: FilterItem<F>[], excluded: FilterItem<F>[]) => {
  const filters = new Set(excluded.map(({ filter }) => filter));
  return items.filter(({ filter }) => !filters.has(filter));
};

const hasOr = <F>(tree: FilterTree<F>): boolean =>
  tree.type === "or" || (tree.type === "and" && tree.children.some(hasOr));

export const getFilterChanges = <F>(
  previousTrees: FilterTrees<F>,
  trees: FilterTrees<F>,
): FilterChanges<F> => {
  const previousItems = getFilterItems(previousTrees);
  const items = getFilterItems(trees);
  const missing = excludeItems(previousItems, items);
  const appeared = excludeItems(items, previousItems);
  const editedCount = Math.min(missing.length, appeared.length);
  return {
    added: appeared.slice(editedCount),
    edited: missing.slice(0, editedCount),
    removed: missing.slice(editedCount),
    isOrAdded: trees.some(hasOr) && !previousTrees.some(hasOr),
  };
};

const getFilterKind = <F>(
  adapter: FilterBarAdapter<F>,
  { filter, treeIndex }: FilterItem<F>,
): FilterKind => {
  const pill = adapter.tree(treeIndex).toPill(filter);
  if (pill.type === "parts") {
    return "column";
  }
  if (pill.editor === undefined) {
    return "segment";
  }
  return pill.editor === CUSTOM_EXPRESSION_EDITOR_KEY
    ? "custom_expression"
    : "column";
};

export const trackFilterBarCustomExpressionCreated = (
  location: FilterBarLocation,
) => {
  trackSimpleEvent({
    event: "filter_bar_custom_expression_created",
    triggered_from: location,
  });
};

export const trackFilterBarChange = <F>({
  previousTrees,
  trees,
  adapter,
  location,
}: TrackFilterBarChangeOpts<F>) => {
  const { added, edited, removed, isOrAdded } = getFilterChanges(
    previousTrees,
    trees,
  );
  const trackFilters = (event: FilterEvent, items: FilterItem<F>[]) =>
    items.forEach((item) =>
      trackSimpleEvent({
        event,
        triggered_from: location,
        event_detail: getFilterKind(adapter, item),
      }),
    );

  trackFilters("filter_bar_filter_edited", edited);
  trackFilters("filter_bar_filter_added", added);
  trackFilters("filter_bar_filter_removed", removed);
  if (isOrAdded) {
    trackSimpleEvent({
      event: "filter_bar_or_added",
      triggered_from: location,
    });
  }
};
