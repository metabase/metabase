import { useEffect, useRef } from "react";
import { usePrevious } from "react-use";

const EXPAND_ON_HOVER_DELAY_MS = 600;

type UseExpandOnHoverOpts = {
  isHovered: boolean;
  isExpanded: boolean;
  onToggleExpand: () => void;
};

export function useExpandOnHover({
  isHovered,
  isExpanded,
  onToggleExpand,
}: UseExpandOnHoverOpts) {
  const wasHovered = usePrevious(isHovered);
  const timeoutId = useRef<number>(undefined);
  useEffect(() => {
    if (!wasHovered && isHovered && !isExpanded) {
      timeoutId.current = window.setTimeout(
        onToggleExpand,
        EXPAND_ON_HOVER_DELAY_MS,
      );
    }
    return () => clearTimeout(timeoutId.current);
  }, [wasHovered, isHovered, isExpanded, onToggleExpand]);
}
