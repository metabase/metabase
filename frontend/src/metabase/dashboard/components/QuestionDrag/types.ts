import type { PrototypeIconName } from "metabase/prototype";
import {
  type CardDisplayType,
  type CardId,
  type MeasureId,
  type TableId,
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

/** The data of a measure that is dragged from the "Add" side panel. */
export type DraggedMeasure = {
  kind: "measure";
  measureId: MeasureId;
  tableId: TableId;
  name: string;
};

export function getDraggedMeasure(data: unknown): DraggedMeasure | null {
  return typeof data === "object" &&
    data != null &&
    "kind" in data &&
    data.kind === "measure" &&
    "measureId" in data &&
    typeof data.measureId === "number" &&
    "tableId" in data &&
    typeof data.tableId === "number" &&
    "name" in data &&
    typeof data.name === "string"
    ? {
        kind: "measure",
        measureId: data.measureId,
        tableId: data.tableId,
        name: data.name,
      }
    : null;
}

/**
 * The data of one part of a saved question that is dragged from the "Add" side panel: the
 * `index`-th thing the question measures, or the `index`-th of its columns.
 */
export type DraggedQuestionPart = {
  kind: "question-part";
  part: "aggregation" | "column";
  cardId: CardId;
  index: number;
  name: string;
  icon: PrototypeIconName;
};

/** Built by the list item that is dragged: an object with this kind is a whole one. */
export const getDraggedQuestionPart = (
  data: unknown,
): DraggedQuestionPart | null => (isDraggedQuestionPart(data) ? data : null);

const isDraggedQuestionPart = (data: unknown): data is DraggedQuestionPart =>
  typeof data === "object" &&
  data != null &&
  "kind" in data &&
  data.kind === "question-part";

/** What can be dragged from the "Add" side panel */
export type DraggedItem =
  | DraggedQuestion
  | DraggedMeasure
  | DraggedQuestionPart;

export const getDraggedItem = (data: unknown): DraggedItem | null =>
  getDraggedQuestion(data) ??
  getDraggedMeasure(data) ??
  getDraggedQuestionPart(data);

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
