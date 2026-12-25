import {
  type DragEndEvent,
  type DragMoveEvent,
  useDndMonitor,
  useDroppable,
} from "@dnd-kit/core";
import { type ReactNode, useEffect, useRef, useState } from "react";

import { NEW_CARD_SIZE } from "metabase/prototype";
import { useDispatch } from "metabase/redux";
import { Box } from "metabase/ui";
import { GRID_MARGINS, GRID_WIDTH } from "metabase/utils/dashboard_grid";

import {
  addDroppedCardSeries,
  addMeasureCard,
  addQuestionPartToDashboard,
} from "../CardQuerySidebar/actions";

import { canCombineWithDashCard } from "./DashCardDropTarget";
import { usePendingDrop } from "./PendingDrop";
import S from "./QuestionDrag.module.css";
import {
  DASHBOARD_GRID_DROP_ID,
  type DraggedQuestion,
  getDashCardDropData,
  getDraggedItem,
} from "./types";

export type GridCell = { col: number; row: number };

type GridBox = { i: string; x: number; y: number; w: number; h: number };

const NEW_CARD_ID = "new-card";

const collides = (a: GridBox, b: GridBox) =>
  a.i !== b.i &&
  a.x < b.x + b.w &&
  b.x < a.x + a.w &&
  a.y < b.y + b.h &&
  b.y < a.y + a.h;

/**
 * Where the new card lands after the grid packs the cards to the top, as
 * react-grid-layout does with `compactType="vertical"`: the cards go in order
 * of row, then column. Each moves up while it has free space above it, then
 * down below any card it overlaps.
 */
function getPackedCell(layout: GridBox[], newCard: GridBox): GridCell {
  const sorted = [...layout, newCard].sort((a, b) => a.y - b.y || a.x - b.x);
  const placed: GridBox[] = [];
  for (const item of sorted) {
    const box = { ...item };
    const bottom = Math.max(0, ...placed.map((p) => p.y + p.h));
    box.y = Math.min(bottom, box.y);
    while (
      box.y > 0 &&
      !placed.some((p) => collides({ ...box, y: box.y - 1 }, p))
    ) {
      box.y--;
    }
    let collision = placed.find((p) => collides(box, p));
    while (collision) {
      box.y = collision.y + collision.h;
      collision = placed.find((p) => collides(box, p));
    }
    if (box.i === NEW_CARD_ID) {
      return { col: box.x, row: box.y };
    }
    placed.push(box);
  }
  return { col: newCard.x, row: newCard.y };
}

type CardSize = { width: number; height: number };

type Point = { x: number; y: number };

// The pointer, from the latest mouse or touch move. The drag's delta can't
// give it: dnd-kit adds the scroll of the sidebar list to the delta.
function usePointer() {
  const pointerRef = useRef<Point | null>(null);
  useEffect(() => {
    const handleMouseMove = (event: MouseEvent) => {
      pointerRef.current = { x: event.clientX, y: event.clientY };
    };
    const handleTouchMove = (event: TouchEvent) => {
      const touch = event.touches[0];
      if (touch) {
        pointerRef.current = { x: touch.clientX, y: touch.clientY };
      }
    };
    // in the capture phase, so the pointer is current when dnd-kit handles
    // the same event
    document.addEventListener("mousemove", handleMouseMove, true);
    document.addEventListener("touchmove", handleTouchMove, true);
    return () => {
      document.removeEventListener("mousemove", handleMouseMove, true);
      document.removeEventListener("touchmove", handleTouchMove, true);
    };
  }, []);
  return pointerRef;
}

/**
 * PROTOTYPE: the dashboard grid as a drop target for questions and measures
 * from the "Add" side panel. A drop on an empty part of the grid adds a card
 * there; a measure's card shows it as a number. A drop on a card that can take more series combines the two. While a
 * question is over the grid, a dashed box shows where the card will go.
 */
export function QuestionGridDropZone({
  width,
  rowHeight,
  layout,
  isEnabled,
  children,
  onAddCard,
}: {
  width: number;
  rowHeight: number;
  /** The cards on the grid now */
  layout: GridBox[];
  isEnabled: boolean;
  children: ReactNode;
  onAddCard: (question: DraggedQuestion, cell: GridCell) => void;
}) {
  const { setNodeRef, node } = useDroppable({
    id: DASHBOARD_GRID_DROP_ID,
    disabled: !isEnabled,
  });
  const [ghost, setGhost] = useState<
    (GridCell & { size: CardSize; origin: Point }) | null
  >(null);
  const pointerRef = usePointer();
  const dispatch = useDispatch();
  const { setGroupingCardId } = usePendingDrop();
  // a confirmation that was left open goes away with the end of editing
  useEffect(() => {
    if (!isEnabled) {
      setGroupingCardId(null);
    }
  }, [isEnabled, setGroupingCardId]);

  // PROTOTYPE: a card that a drop made offers another grouping too. The card is the
  // one that the grid didn't have when the drop was made.
  const idsBeforeDropRef = useRef<Set<string> | null>(null);
  const expectNewCard = () => {
    idsBeforeDropRef.current = new Set(layout.map((item) => item.i));
  };
  useEffect(() => {
    const idsBeforeDrop = idsBeforeDropRef.current;
    const newCard =
      idsBeforeDrop == null
        ? undefined
        : layout.find((item) => !idsBeforeDrop.has(item.i));
    if (newCard != null) {
      idsBeforeDropRef.current = null;
      setGroupingCardId(Number(newCard.i));
    }
  }, [layout, setGroupingCardId]);

  const [marginX, marginY] = GRID_MARGINS.desktop;
  const cellWidth = (width - marginX * (GRID_WIDTH - 1)) / GRID_WIDTH;

  // The grid's top left corner, on the screen and inside this box. The grid
  // has space above it, so it does not start at the top of this box.
  const getGridRect = () => {
    const zone = node.current;
    // react-grid-layout gives its root element this class
    const grid = zone?.querySelector(".react-grid-layout") ?? zone;
    if (!zone || !grid) {
      return null;
    }
    const zoneRect = zone.getBoundingClientRect();
    const gridRect = grid.getBoundingClientRect();
    return {
      left: gridRect.left,
      top: gridRect.top,
      origin: {
        x: gridRect.left - zoneRect.left,
        y: gridRect.top - zoneRect.top,
      },
    };
  };

  // The cell of the card's top left corner. The card is centered on the
  // pointer, stays inside the grid, and moves up as the grid packs it.
  const getCell = (pointer: Point, size: CardSize): GridCell | null => {
    const rect = getGridRect();
    if (!rect) {
      return null;
    }
    const col = Math.round(
      (pointer.x - rect.left) / (cellWidth + marginX) - size.width / 2,
    );
    const row = Math.round(
      (pointer.y - rect.top) / (rowHeight + marginY) - size.height / 2,
    );
    return getPackedCell(layout, {
      i: NEW_CARD_ID,
      x: Math.min(Math.max(col, 0), GRID_WIDTH - size.width),
      y: Math.max(row, 0),
      w: size.width,
      h: size.height,
    });
  };

  // every new card that shows data starts at one size
  const getSize = () => NEW_CARD_SIZE;

  const updateGhost = (event: DragMoveEvent) => {
    const item = getDraggedItem(event.active.data.current);
    const pointer = pointerRef.current;
    if (!item || !pointer || event.over?.id !== DASHBOARD_GRID_DROP_ID) {
      setGhost(null);
      return;
    }
    const size = getSize();
    const cell = getCell(pointer, size);
    const origin = getGridRect()?.origin;
    setGhost(cell && origin ? { ...cell, size, origin } : null);
  };

  const handleDragEnd = (event: DragEndEvent) => {
    setGhost(null);
    const item = getDraggedItem(event.active.data.current);
    if (!item || !event.over) {
      return;
    }
    const target = getDashCardDropData(event.over.data.current);
    // a card that can't take the question keeps it out
    if (target) {
      if (!canCombineWithDashCard(target.dashcardId)) {
        return;
      }
      // the drop is applied at once, and the card then offers another grouping
      setGroupingCardId(target.dashcardId);
      if (item.kind === "question-part") {
        dispatch(
          addQuestionPartToDashboard({
            cardId: item.cardId,
            part: { kind: item.part, index: item.index },
            dashcardId: target.dashcardId,
          }),
        );
        return;
      }
      // it becomes a series of the card, in the card's side panel
      dispatch(addDroppedCardSeries({ dashcardId: target.dashcardId, item }));
      return;
    }
    const pointer = pointerRef.current;
    if (event.over.id === DASHBOARD_GRID_DROP_ID && pointer) {
      const size = getSize();
      const cell = getCell(pointer, size);
      if (cell) {
        expectNewCard();
      }
      if (cell && item.kind === "measure") {
        dispatch(
          addMeasureCard({
            measureId: item.measureId,
            tableId: item.tableId,
            position: { ...cell, size_x: size.width, size_y: size.height },
          }),
        );
      } else if (cell && item.kind === "question") {
        onAddCard(item, cell);
      } else if (cell && item.kind === "question-part") {
        dispatch(
          addQuestionPartToDashboard({
            cardId: item.cardId,
            part: { kind: item.part, index: item.index },
            position: { ...cell, size_x: size.width, size_y: size.height },
          }),
        );
      }
    }
  };

  useDndMonitor({
    onDragMove: updateGhost,
    onDragOver: updateGhost,
    onDragEnd: handleDragEnd,
    onDragCancel: () => setGhost(null),
  });

  return (
    <Box ref={setNodeRef} pos="relative" w="100%">
      {children}
      {ghost && (
        <Box
          className={S.dropGhost}
          style={{
            left: ghost.origin.x + ghost.col * (cellWidth + marginX),
            top: ghost.origin.y + ghost.row * (rowHeight + marginY),
            width:
              ghost.size.width * cellWidth + (ghost.size.width - 1) * marginX,
            height:
              ghost.size.height * rowHeight + (ghost.size.height - 1) * marginY,
          }}
        />
      )}
    </Box>
  );
}
