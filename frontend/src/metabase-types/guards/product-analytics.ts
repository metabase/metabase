import {
  type Card,
  PRODUCT_ANALYTICS_KINDS,
  type ProductAnalyticsKind,
  type UnsavedCard,
} from "metabase-types/api";

import { isSavedCard } from "./card";

/** A saved product analysis. */
export function isProductAnalysisCard(
  card: Card | UnsavedCard,
): card is Card & { type: "product-analysis" } {
  return isSavedCard(card) && card.type === "product-analysis";
}

export function isProductAnalyticsKind(
  value: unknown,
): value is ProductAnalyticsKind {
  return PRODUCT_ANALYTICS_KINDS.some((kind) => kind === value);
}
