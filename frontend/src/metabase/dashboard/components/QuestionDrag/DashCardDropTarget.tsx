import { useDroppable } from "@dnd-kit/core";
import { useEffect } from "react";

import type { CardId, DashCardId } from "metabase-types/api";

import {
  type DashCardDropData,
  getDashCardDropId,
  getDraggedQuestion,
} from "./types";

// The cards that can take the question that is dragged now, by dashcard id
const combinableCards = new Set<DashCardId>();

export const canCombineWithDashCard = (dashcardId: DashCardId) =>
  combinableCards.has(dashcardId);

/**
 * PROTOTYPE: makes a card a drop target for questions from the "Add" side
 * panel. The card takes any question it doesn't have yet, as a series. Cards
 * that can't take the dragged question are dimmed for the whole drag.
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
  const draggedQuestion = getDraggedQuestion(active?.data.current);
  const canTake =
    isEnabled &&
    draggedQuestion != null &&
    !usedCardIds.includes(draggedQuestion.cardId);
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
    isDimmed: draggedQuestion != null && !canTake,
    isDropTarget: canCombine,
  };
}
