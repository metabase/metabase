import { useCallback, useMemo, useState } from "react";

export type UseListSelectReturnValue<T> = {
  clear: () => void;
  getIsSelected: (item: T) => boolean;
  deselectItems: (items: T[]) => void;
  selected: T[];
  selectItems: (items: T[]) => void;
  toggleItem: (item: T) => void;
};

export function useListSelect<T>(
  keyFn: (item: T) => string,
): UseListSelectReturnValue<T> {
  const [selectedByKey, setSelectedByKey] = useState<ReadonlyMap<string, T>>(
    new Map(),
  );

  const getIsSelected = useCallback(
    (item: T) => selectedByKey.has(keyFn(item)),
    [keyFn, selectedByKey],
  );

  const selectItems = useCallback(
    (items: T[]) => {
      setSelectedByKey((previous) => {
        const next = new Map(previous);
        items.forEach((item) => next.set(keyFn(item), item));
        return next;
      });
    },
    [keyFn],
  );

  const deselectItems = useCallback(
    (items: T[]) => {
      setSelectedByKey((previous) => {
        const next = new Map(previous);
        items.forEach((item) => next.delete(keyFn(item)));
        return next;
      });
    },
    [keyFn],
  );

  const toggleItem = useCallback(
    (item: T) => {
      setSelectedByKey((previous) => {
        const key = keyFn(item);
        const next = new Map(previous);
        if (next.has(key)) {
          next.delete(key);
        } else {
          next.set(key, item);
        }
        return next;
      });
    },
    [keyFn],
  );

  const clear = useCallback(() => {
    setSelectedByKey(new Map());
  }, []);

  const selected = useMemo(
    () => Array.from(selectedByKey.values()),
    [selectedByKey],
  );

  return {
    clear,
    deselectItems,
    getIsSelected,
    selected,
    selectItems,
    toggleItem,
  };
}
