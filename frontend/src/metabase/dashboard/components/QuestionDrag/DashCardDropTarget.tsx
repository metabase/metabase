import { useDroppable } from "@dnd-kit/core";
import { skipToken } from "@reduxjs/toolkit/query";
import cx from "classnames";
import { useEffect, useRef } from "react";
import { t } from "ttag";

import { useGetCardDimensionOptionsQuery } from "metabase/api";
import type { VisualizerVizDefinitionWithColumns } from "metabase/redux/store/visualizer";
import { Box, Icon, Text } from "metabase/ui";
import {
  getCardAxis,
  getSharedGroupingColumn,
} from "metabase/visualizer/components/VisualizationEditor/card-axis";
import type {
  CardId,
  DashCardId,
  VisualizerDimensionOverride,
} from "metabase-types/api";

import S from "./QuestionDrag.module.css";
import {
  type DashCardDropData,
  getDashCardDropId,
  getDraggedQuestion,
} from "./types";

type InitialStateGetter = () => VisualizerVizDefinitionWithColumns | null;

// The cards that a question can be combined with, by dashcard id. Each gives
// the visualizer state that it starts from.
const initialStateGetters = new Map<DashCardId, InitialStateGetter>();

export const getDashCardInitialState = (dashcardId: DashCardId) =>
  initialStateGetters.get(dashcardId)?.() ?? null;

// The cards that can take the question that is dragged now, by dashcard id
const combinableCards = new Set<DashCardId>();

export const canCombineWithDashCard = (dashcardId: DashCardId) =>
  combinableCards.has(dashcardId);

/** What happens when the dragged question is dropped on the card */
export type DashCardDropStatus =
  | { state: "checking" }
  | { state: "combine"; detail?: string }
  | { state: "blocked"; title: string; reason?: string };

/**
 * PROTOTYPE: makes a card a drop target for questions from the "Add questions"
 * sidebar. While a question is over the card, it checks if the two can be
 * combined, with the same rules as "Add series" in the visualization editor.
 */
export function useDashCardQuestionDrop({
  dashcardId,
  isEnabled,
  canTakeSeries,
  isNumber,
  mainCardId,
  mainOverride,
  usedCardIds,
  hasNoCheck = false,
  getInitialState,
}: {
  dashcardId: DashCardId;
  isEnabled: boolean;
  /** The chart type of the card can show several series */
  canTakeSeries: boolean;
  /**
   * The card shows one number with no x-axis. It can be grouped by a
   * dimension it shares with the question, to show both.
   */
  isNumber: boolean;
  /** The question the card started from */
  mainCardId: CardId | null;
  /** The column the card regroups its main question by */
  mainOverride: VisualizerDimensionOverride | undefined;
  /** The questions in the card already */
  usedCardIds: CardId[];
  /**
   * PROTOTYPE: in "Card builder", the card takes any question it doesn't have
   * yet, and shows nothing about it. Cards that can't take the dragged
   * question are dimmed for the whole drag (`isDimmed`).
   */
  hasNoCheck?: boolean;
  getInitialState: InitialStateGetter;
}) {
  const getInitialStateRef = useRef(getInitialState);
  getInitialStateRef.current = getInitialState;

  useEffect(() => {
    initialStateGetters.set(dashcardId, () => getInitialStateRef.current());
    return () => {
      initialStateGetters.delete(dashcardId);
    };
  }, [dashcardId]);

  const data: DashCardDropData = { kind: "dashcard", dashcardId };
  const { setNodeRef, isOver, active } = useDroppable({
    id: getDashCardDropId(dashcardId),
    data,
    disabled: !isEnabled,
  });
  const draggedQuestion = getDraggedQuestion(active?.data.current);
  const question = isOver ? draggedQuestion : null;
  const isQuestionOver = isEnabled && question != null;
  const isAlreadyInCard =
    question != null && usedCardIds.includes(question.cardId);
  const shouldCheck =
    !hasNoCheck &&
    isQuestionOver &&
    (canTakeSeries || isNumber) &&
    !isAlreadyInCard;
  const canTakeWithNoCheck =
    hasNoCheck &&
    isEnabled &&
    draggedQuestion != null &&
    !usedCardIds.includes(draggedQuestion.cardId);

  const mainOptions = useGetCardDimensionOptionsQuery(
    shouldCheck && mainCardId != null
      ? { card_ids: [mainCardId], include_columns: true }
      : skipToken,
  );
  const axis =
    mainCardId != null
      ? getCardAxis(mainOptions.data?.[mainCardId], mainOverride)
      : null;
  const questionOptions = useGetCardDimensionOptionsQuery(
    shouldCheck && !isNumber && axis && question
      ? { card_ids: [question.cardId], axis }
      : skipToken,
  );
  const questionColumns = useGetCardDimensionOptionsQuery(
    shouldCheck && isNumber && question
      ? { card_ids: [question.cardId], include_columns: true }
      : skipToken,
  );

  const getNumberStatus = (): DashCardDropStatus => {
    if (
      mainOptions.isFetching ||
      questionColumns.isFetching ||
      !question ||
      mainCardId == null
    ) {
      return { state: "checking" };
    }
    const column = getSharedGroupingColumn(
      mainOptions.data?.[mainCardId],
      questionColumns.data?.[question.cardId],
    );
    return column
      ? {
          state: "combine",
          detail: t`Both get grouped by ${column.categoryName}`,
        }
      : {
          state: "blocked",
          title: t`Not compatible with this card`,
          reason: t`It has no dimension in common with this card.`,
        };
  };

  const getStatus = (): DashCardDropStatus => {
    if (isAlreadyInCard) {
      return { state: "blocked", title: t`This question is already here` };
    }
    if (isNumber) {
      return getNumberStatus();
    }
    if (!canTakeSeries) {
      return {
        state: "blocked",
        title: t`This chart can't show more than one series`,
      };
    }
    if (
      mainOptions.isFetching ||
      (mainOptions.isUninitialized && shouldCheck)
    ) {
      return { state: "checking" };
    }
    if (!axis) {
      return {
        state: "blocked",
        title: t`This card can't take another series`,
        reason: t`Its x-axis can't be shared.`,
      };
    }
    if (questionOptions.isFetching || !question) {
      return { state: "checking" };
    }
    const options = questionOptions.data?.[question.cardId];
    if (!options) {
      return { state: "checking" };
    }
    if (!options.supported) {
      return {
        state: "blocked",
        title: t`Not compatible with this card`,
        reason: options.reason,
      };
    }
    if (!options.axis || options.axis.status === "incompatible") {
      return {
        state: "blocked",
        title: t`Not compatible with this card`,
        reason: options.axis?.reason,
      };
    }
    return { state: "combine" };
  };

  const status = isQuestionOver && !hasNoCheck ? getStatus() : null;
  const canCombine = hasNoCheck
    ? isOver && canTakeWithNoCheck
    : status?.state === "combine";
  useEffect(() => {
    if (canCombine) {
      combinableCards.add(dashcardId);
    } else {
      combinableCards.delete(dashcardId);
    }
  }, [canCombine, dashcardId]);

  return {
    setNodeRef,
    dropStatus: status,
    isDimmed: hasNoCheck && draggedQuestion != null && !canTakeWithNoCheck,
    isDropTarget: hasNoCheck && canCombine,
  };
}

/** Shown over a card while a question is dragged over it */
export function DashCardDropOverlay({
  status,
}: {
  status: DashCardDropStatus;
}) {
  const isBlocked = status.state === "blocked";
  return (
    <Box
      className={cx(S.cardDropTarget, { [S.isBlocked]: isBlocked })}
      data-testid="dashcard-drop-overlay"
    >
      <Icon name={isBlocked ? "warning" : "add"} />
      <Text c="inherit" fw="bold" ta="center">
        {status.state === "blocked"
          ? status.title
          : status.state === "checking"
            ? t`Checking…`
            : t`Drop to combine`}
      </Text>
      {status.state === "blocked" && status.reason && (
        <Text c="inherit" size="sm" ta="center">
          {status.reason}
        </Text>
      )}
      {status.state === "combine" && status.detail && (
        <Text c="inherit" size="sm" ta="center">
          {status.detail}
        </Text>
      )}
    </Box>
  );
}
