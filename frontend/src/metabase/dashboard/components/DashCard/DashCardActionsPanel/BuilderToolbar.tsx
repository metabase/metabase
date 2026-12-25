import { autoUpdate, offset, shift, useFloating } from "@floating-ui/react";
import type { MouseEvent, ReactNode } from "react";
import { useEffect, useLayoutEffect, useRef, useState } from "react";

import { Box, Portal } from "metabase/ui";

import S from "./DashCardActionsPanel.module.css";

const GAP_PX = 12;
const VIEWPORT_PADDING_PX = 8;

interface Point {
  x: number;
  y: number;
}

/** Whether `point` is in `rect`, made taller at the bottom by `extraBottom`. */
const isInRect = (point: Point, rect: DOMRect, extraBottom = 0) =>
  point.x >= rect.left &&
  point.x <= rect.right &&
  point.y >= rect.top &&
  point.y <= rect.bottom + extraBottom;

interface Props {
  children: ReactNode;
  onMouseDown: (event: MouseEvent) => void;
}

/**
 * PROTOTYPE: the "Card builder" toolbar of a dashboard card, above the card's right corner while
 * the pointer is on the card. Render it as a direct child of the card's element.
 */
export function BuilderToolbar({ children, onMouseDown }: Props) {
  const anchorRef = useRef<HTMLSpanElement>(null);
  const [card, setCard] = useState<HTMLElement | null>(null);
  const [isOpen, setIsOpen] = useState(false);

  useLayoutEffect(() => {
    setCard(anchorRef.current?.parentElement ?? null);
  }, []);

  // The toolbar is in a portal: the cards' scroll container would cut off the
  // toolbar of a card in the first row.
  const { refs, floatingStyles } = useFloating({
    open: isOpen,
    placement: "top-end",
    middleware: [offset(GAP_PX), shift({ padding: VIEWPORT_PADDING_PX })],
    whileElementsMounted: autoUpdate,
    elements: { reference: card },
  });

  useEffect(() => {
    if (!card) {
      return;
    }
    // no toolbar while the card is dragged or resized
    const handleMouseMove = (event: globalThis.MouseEvent) => {
      if (event.buttons === 0) {
        setIsOpen(true);
      }
    };
    const handleMouseDown = () => setIsOpen(false);
    card.addEventListener("mousemove", handleMouseMove);
    card.addEventListener("mousedown", handleMouseDown);
    return () => {
      card.removeEventListener("mousemove", handleMouseMove);
      card.removeEventListener("mousedown", handleMouseDown);
    };
  }, [card]);

  // The toolbar stays while the pointer is on the card, on the toolbar, or in
  // the gap between the two. The positions are compared, as hover events
  // would close the toolbar in the gap.
  useEffect(() => {
    if (!card || !isOpen) {
      return;
    }
    const handleMouseMove = (event: globalThis.MouseEvent) => {
      const toolbar = refs.floating.current;
      // a menu of the toolbar is open: the pointer leaves the card to reach it
      if (toolbar?.querySelector('[aria-expanded="true"]') != null) {
        return;
      }
      const point = { x: event.clientX, y: event.clientY };
      const isOnCard = isInRect(point, card.getBoundingClientRect());
      const isOnToolbarOrGap =
        toolbar != null &&
        isInRect(point, toolbar.getBoundingClientRect(), GAP_PX + 1);
      if (!isOnCard && !isOnToolbarOrGap) {
        setIsOpen(false);
      }
    };
    document.addEventListener("mousemove", handleMouseMove);
    return () => document.removeEventListener("mousemove", handleMouseMove);
  }, [card, isOpen, refs]);

  return (
    <>
      <span ref={anchorRef} hidden />
      {isOpen && (
        <Portal>
          <Box
            ref={refs.setFloating}
            style={floatingStyles}
            className={S.BuilderToolbar}
            data-testid="dashboardcard-actions-panel"
            data-dontdrag
            onMouseDown={onMouseDown}
          >
            {children}
          </Box>
        </Portal>
      )}
    </>
  );
}
