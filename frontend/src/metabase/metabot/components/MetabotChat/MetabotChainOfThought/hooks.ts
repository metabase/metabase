import { useDisclosure } from "@mantine/hooks";
import { useEffect, useRef, useState } from "react";

import { PREVIEW_MIN_MS } from "./constants";

export const useAutoCollapseOnSettle = (isStreaming: boolean) => {
  const [open, { toggle, close }] = useDisclosure(false);
  const hasSettledRef = useRef(false);

  useEffect(() => {
    if (!isStreaming && !hasSettledRef.current) {
      hasSettledRef.current = true;
      close();
    }
  }, [isStreaming, close]);

  return { open, toggle };
};

// meter quick bursts of steps to prevent strobing when enabled
export const useMeteredLabel = (target: string, enabled: boolean): string => {
  const [shown, setShown] = useState(target);
  const queueRef = useRef<string[]>([]);
  const lastRef = useRef(target);
  const lockedRef = useRef(false);

  useEffect(() => {
    if (!enabled) {
      queueRef.current = [];
      lockedRef.current = false;
      lastRef.current = target;
      setShown(target);
      return;
    }
    if (target === lastRef.current) {
      return;
    }
    lastRef.current = target;
    if (lockedRef.current) {
      queueRef.current.push(target);
    } else {
      lockedRef.current = true;
      setShown(target);
    }
  }, [target, enabled]);

  useEffect(() => {
    if (!lockedRef.current) {
      return;
    }
    const id = setTimeout(() => {
      const next = queueRef.current.shift();
      if (next === undefined) {
        lockedRef.current = false;
      } else {
        setShown(next);
      }
    }, PREVIEW_MIN_MS);
    return () => clearTimeout(id);
  }, [shown]);

  return enabled ? shown : target;
};
