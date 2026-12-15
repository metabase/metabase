import {
  type FocusEvent,
  type KeyboardEvent,
  useEffect,
  useRef,
  useState,
} from "react";

import { isFocusVisible } from "metabase/utils/focus-visible";

import type { SegmentedControlItem } from "./index";

/**
 * Tracks which item is hovered or keyboard-focused. `getTargetProps(value).opened`
 * is true for that item, so it should only open a tooltip the item actually has.
 */
export function useItemTooltip<Value extends string>(
  data: readonly SegmentedControlItem<Value>[],
) {
  const [hoveredValue, setHoveredValue] = useState<Value | null>(null);
  const [focusedValue, setFocusedValue] = useState<Value | null>(null);
  const activeTooltipValue = hoveredValue ?? focusedValue;
  const closeTimer = useRef<ReturnType<typeof setTimeout>>(undefined);
  const hasHelp = Boolean(
    data.find((item) => item.value === activeTooltipValue)?.tooltip,
  );

  useEffect(() => () => clearTimeout(closeTimer.current), []);

  useEffect(() => {
    if (!hasHelp) {
      return;
    }

    const dismiss = (event: globalThis.KeyboardEvent) => {
      if (event.key === "Escape") {
        clearTimeout(closeTimer.current);
        setHoveredValue(null);
        setFocusedValue(null);
      }
    };
    document.addEventListener("keydown", dismiss);
    return () => document.removeEventListener("keydown", dismiss);
  }, [hasHelp]);

  const getItemValue = (target: EventTarget) => {
    if (!(target instanceof HTMLInputElement)) {
      return null;
    }

    const item = data.find((item) => item.value === target.value);
    return item?.value ?? null;
  };

  const handleFocus = (event: FocusEvent<HTMLElement>) => {
    // the tooltip only follows keyboard focus so it doesn't stay open after the pointer leaves.
    if (!isFocusVisible(event.target)) {
      return;
    }

    setHoveredValue(null);
    setFocusedValue(getItemValue(event.target));
  };

  const handleBlur = () => {
    setFocusedValue(null);
  };

  const handleKeyDown = (event: KeyboardEvent<HTMLElement>) => {
    if (event.key === "Escape") {
      setHoveredValue(null);
      setFocusedValue(null);
    }
  };

  const getTargetProps = (value: Value, hasHelp: boolean) => ({
    opened: activeTooltipValue === value,
    onMouseEnter: () => {
      clearTimeout(closeTimer.current);
      setHoveredValue(value);
    },
    onMouseLeave: () => {
      clearTimeout(closeTimer.current);
      if (hasHelp) {
        closeTimer.current = setTimeout(() => setHoveredValue(null), 300);
      } else {
        setHoveredValue(null);
      }
    },
  });

  return {
    getTargetProps,
    handleFocus,
    handleBlur,
    handleKeyDown,
  };
}
