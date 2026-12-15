import { type RefObject, useLayoutEffect, useState } from "react";
import _ from "underscore";

import resizeObserver from "metabase/utils/resize-observer";

export interface ListItemWidths {
  itemWidths: number[];
  availableWidth: number;
  gap: number;
}

interface UseListItemWidthsOptions {
  listRef: RefObject<HTMLElement | null>;
  itemCount: number;
}

/** Widths of a list's first `itemCount` children, its own width and its gap, kept up to date */
export function useListItemWidths({
  listRef,
  itemCount,
}: UseListItemWidthsOptions): ListItemWidths | null {
  const [measurement, setMeasurement] = useState<ListItemWidths | null>(null);
  const measuredItemCount = measurement?.itemWidths.length;

  // `measuredItemCount`: the items can render a pass after the list
  useLayoutEffect(() => {
    const list = listRef.current;
    if (!list) {
      setMeasurement(null);
      return;
    }

    const measure = () => {
      const next = measureList(list, itemCount);
      setMeasurement((previous) =>
        _.isEqual(previous, next) ? previous : next,
      );
    };
    measure();

    let observedElements: Element[] = [];
    const unobserveAll = () =>
      observedElements.forEach((element) =>
        resizeObserver.unsubscribe(element, measure),
      );
    const observeListAndItems = () => {
      unobserveAll();
      observedElements = [list, ...Array.from(list.children)];
      observedElements.forEach((element) =>
        resizeObserver.subscribe(element, measure),
      );
    };
    observeListAndItems();

    // Catches filters swapped at the same count, like on a tab switch
    const mutationObserver = new MutationObserver(observeListAndItems);
    mutationObserver.observe(list, { childList: true });

    return () => {
      mutationObserver.disconnect();
      unobserveAll();
    };
  }, [listRef, itemCount, measuredItemCount]);

  return measurement;
}

function measureList(list: HTMLElement, itemCount: number): ListItemWidths {
  return {
    itemWidths: Array.from(list.children)
      .slice(0, itemCount)
      .map((child) => child.getBoundingClientRect().width),
    availableWidth: list.getBoundingClientRect().width,
    gap: parseFloat(getComputedStyle(list).columnGap) || 0,
  };
}
