import {
  type Card,
  LEGEND_POSITIONS,
  type LegendPosition,
  type LineStyle,
  type UnsavedCard,
} from "metabase-types/api";

import { isObject } from "./common";

export function isQuestionCard(value: unknown): value is Card | UnsavedCard {
  return (
    isObject(value) &&
    isObject(value.dataset_query) &&
    (value.dataset_query.database == null ||
      typeof value.dataset_query.database === "number") &&
    typeof value.display === "string" &&
    isObject(value.visualization_settings) &&
    (value.id == null || typeof value.id === "number")
  );
}

export function isSavedCard(card: Card | UnsavedCard): card is Card {
  return "id" in card && card.id != null;
}

const LINE_STYLES: LineStyle[] = ["solid", "dashed", "dotted"];

export function isLineStyle(value: string): value is LineStyle {
  return LINE_STYLES.some((style) => style === value);
}

export function isLegendPosition(value: unknown): value is LegendPosition {
  return LEGEND_POSITIONS.some((position) => position === value);
}
