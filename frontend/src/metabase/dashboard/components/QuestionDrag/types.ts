import {
  type CardDisplayType,
  type CardId,
  isCardDisplayType,
} from "metabase-types/api";

/** The data of a question that is dragged from the "Add questions" sidebar. */
export type DraggedQuestion = {
  kind: "question";
  cardId: CardId;
  name: string;
  display: CardDisplayType;
  isMetric: boolean;
};

export const DASHBOARD_GRID_DROP_ID = "dashboard-grid";

export const getDashCardDropId = (dashcardId: number) =>
  `dashcard:${dashcardId}`;

export function getDraggedQuestion(data: unknown): DraggedQuestion | null {
  return typeof data === "object" &&
    data != null &&
    "kind" in data &&
    data.kind === "question" &&
    "cardId" in data &&
    typeof data.cardId === "number" &&
    "name" in data &&
    typeof data.name === "string" &&
    "display" in data &&
    isCardDisplayType(data.display)
    ? {
        kind: "question",
        cardId: data.cardId,
        name: data.name,
        display: data.display,
        isMetric: "isMetric" in data && data.isMetric === true,
      }
    : null;
}

/** The data of a card's drop target */
export type DashCardDropData = { kind: "dashcard"; dashcardId: number };

export function getDashCardDropData(data: unknown): DashCardDropData | null {
  return typeof data === "object" &&
    data != null &&
    "kind" in data &&
    data.kind === "dashcard" &&
    "dashcardId" in data &&
    typeof data.dashcardId === "number"
    ? { kind: "dashcard", dashcardId: data.dashcardId }
    : null;
}
