import MetabaseSettings from "metabase/utils/settings";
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

export function productAnalysis(
  cardId: CardId,
  { includeSiteUrl = false }: { includeSiteUrl?: boolean } = {},
): string {
  const siteUrl = includeSiteUrl ? MetabaseSettings.get("site-url") : "";
  return `${siteUrl}${PRODUCT_ANALYSIS_ROOT_URL}/${cardId}`;
}
