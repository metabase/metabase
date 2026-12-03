import { useCallback, useMemo, useState } from "react";

type UseProgressiveLoaderOptions<T> = {
  items: T[];
  getItemId: (item: T) => string;
  chunkSize: number;
};

export const useProgressiveLoader = <T>({
  items,
  getItemId,
  chunkSize,
}: UseProgressiveLoaderOptions<T>) => {
  const [progress, setProgress] = useState(() => ({
    items,
    readyIds: new Set<string>(),
  }));
  if (progress.items !== items) {
    setProgress({ items, readyIds: new Set<string>() });
  }

  const markItemAsReady = useCallback(
    (id: string) => {
      setProgress((current) => {
        if (current.items !== items || current.readyIds.has(id)) {
          return current;
        }
        return { items, readyIds: new Set(current.readyIds).add(id) };
      });
    },
    [items],
  );

  const firstPendingIndex = items.findIndex(
    (item) => !progress.readyIds.has(getItemId(item)),
  );
  const visibleCount =
    firstPendingIndex === -1
      ? items.length
      : (Math.floor(firstPendingIndex / chunkSize) + 1) * chunkSize;
  const visibleItems = useMemo(
    () => items.slice(0, visibleCount),
    [items, visibleCount],
  );

  return [visibleItems, markItemAsReady] as const;
};
