import { useDroppable } from "@dnd-kit/core";
import { useEffect } from "react";

import type { CardId, DashCardId } from "metabase-types/api";

import {
  type DashCardDropData,
  getDashCardDropId,
  getDraggedItem,
} from "./types";

// The cards that can take the question that is dragged now, by dashcard id
const combinableCards = new Set<DashCardId>();

export const canCombineWithDashCard = (dashcardId: DashCardId) =>
  combinableCards.has(dashcardId);

/**
 * PROTOTYPE: makes a card a drop target for questions from the "Add" side
 * panel. The card takes any question it doesn't have yet, as a series. Cards
 * that can't take the dragged question are dimmed for the whole drag. The one
 * under the pointer that can take it has `isDropTarget`.
 */
export function useDashCardQuestionDrop({
  dashcardId,
  isEnabled,
  usedCardIds,
}: {
  dashcardId: DashCardId;
  isEnabled: boolean;
  /** The questions in the card already */
  usedCardIds: CardId[];
}) {
  const data: DashCardDropData = { kind: "dashcard", dashcardId };
  const { setNodeRef, isOver, active } = useDroppable({
    id: getDashCardDropId(dashcardId),
    data,
    disabled: !isEnabled,
  });
  const draggedItem = getDraggedItem(active?.data.current);
  // only a whole question can be on the card already: anything else is always something to add
  const canTake =
    isEnabled &&
    draggedItem != null &&
    (draggedItem.kind !== "question" ||
      !usedCardIds.includes(draggedItem.cardId));
  const canCombine = isOver && canTake;

  useEffect(() => {
    if (canCombine) {
      combinableCards.add(dashcardId);
    } else {
      combinableCards.delete(dashcardId);
    }
  }, [canCombine, dashcardId]);

  return {
    setNodeRef,
    /** Something from the "Add" side panel is being dragged, over this card or not */
    isDragging: draggedItem != null,
    isDimmed: draggedItem != null && !canTake,
    isDropTarget: canCombine,
  };
}
