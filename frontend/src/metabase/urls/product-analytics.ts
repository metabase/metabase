import type { CardId, ProductAnalyticsKind, TableId } from "metabase-types/api";

export const PRODUCT_ANALYSIS_ROOT_URL = "/product-analysis";

export function newProductAnalysis(
  kind: ProductAnalyticsKind,
  tableId?: TableId,
): string {
  const params = new URLSearchParams({ kind });
  if (tableId !== undefined) {
    params.set("table", String(tableId));
  }
  return `${PRODUCT_ANALYSIS_ROOT_URL}/new?${params.toString()}`;
}

export function productAnalysis(cardId: CardId): string {
  return `${PRODUCT_ANALYSIS_ROOT_URL}/${cardId}`;
}
