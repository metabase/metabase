import {
  type Card,
  type JsProductAnalysis,
  PRODUCT_ANALYTICS_KINDS,
  type ProductAnalyticsKind,
  type UnsavedCard,
} from "metabase-types/api";

import { isSavedCard } from "./card";
import { isObject } from "./common";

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

/**
 * Whether a value can be read as an analysis's JSON: an object with an
 * analysis's kind. Lib checks the rest as it reads it.
 */
export function isJsProductAnalysis(
  value: unknown,
): value is JsProductAnalysis {
  return isObject(value) && isProductAnalyticsKind(value.kind);
}
