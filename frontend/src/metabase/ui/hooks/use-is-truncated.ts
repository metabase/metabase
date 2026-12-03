import { useLayoutEffect, useRef, useState } from "react";

import resizeObserver from "metabase/utils/resize-observer";

type UseIsTruncatedProps = {
  disabled?: boolean;
  ignoreHeightTruncation?: boolean;
};

export const useIsTruncated = <E extends Element>({
  disabled = false,
  ignoreHeightTruncation = false,
}: UseIsTruncatedProps = {}) => {
  const ref = useRef<E | null>(null);
  const [isTruncated, setIsTruncated] = useState(false);

  useLayoutEffect(() => {
    const element = ref.current;

    if (!element || disabled) {
      return;
    }

    const handleResize = () => {
      setIsTruncated(getIsTruncated(element, ignoreHeightTruncation));
    };

    handleResize();
    resizeObserver.subscribe(element, handleResize);

    return () => {
      resizeObserver.unsubscribe(element, handleResize);
    };
  }, [disabled, ignoreHeightTruncation]);

  return { isTruncated, ref };
};

const getIsTruncated = (
  element: Element,
  ignoreHeightTruncation = false,
): boolean => {
  const range = document.createRange();
  range.selectNodeContents(element);
  const elementRect = element.getBoundingClientRect();
  const rangeRect = range.getBoundingClientRect();

  if (ignoreHeightTruncation) {
    return rangeRect.width > elementRect.width;
  }

  return (
    rangeRect.height > elementRect.height || rangeRect.width > elementRect.width
  );
};

export const useAreAnyTruncated = <E extends Element>({
  disabled = false,
  ignoreHeightTruncation = false,
  elementsKey,
}: UseIsTruncatedProps & { elementsKey?: string } = {}) => {
  const ref = useRef(new Map<string, E>());
  const [truncationStatusByKey, setTruncationStatusByKey] = useState<
    Map<string, boolean>
  >(new Map());

  useLayoutEffect(() => {
    const elementsMap = ref.current;
    setTruncationStatusByKey((statuses) =>
      statuses.size ? new Map<string, boolean>() : statuses,
    );

    if (!elementsMap.size || disabled) {
      return;
    }
    const unsubscribeFns: (() => void)[] = [];

    [...elementsMap.entries()].forEach(([elementKey, element]) => {
      const handleResize = () => {
        const isTruncated = getIsTruncated(element, ignoreHeightTruncation);
        setTruncationStatusByKey((statuses) => {
          const newStatuses = new Map(statuses);
          newStatuses.set(elementKey, isTruncated);
          return newStatuses;
        });
      };
      let timeout: ReturnType<typeof setTimeout> | undefined;
      const handleResizeDebounced = () => {
        clearTimeout(timeout);
        timeout = setTimeout(handleResize, 200);
      };
      resizeObserver.subscribe(element, handleResizeDebounced);
      unsubscribeFns.push(() => {
        clearTimeout(timeout);
        resizeObserver.unsubscribe(element, handleResizeDebounced);
      });
    });

    return () => {
      unsubscribeFns.forEach((fn) => fn());
    };
  }, [disabled, elementsKey, ignoreHeightTruncation]);

  const areAnyTruncated = [...truncationStatusByKey.values()].some(Boolean);
  return { areAnyTruncated, ref };
};
