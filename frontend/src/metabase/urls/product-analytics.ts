import MetabaseSettings from "metabase/utils/settings";
import type { CardId, ProductAnalyticsKind, TableId } from "metabase-types/api";

export function newProductAnalysis(
  kind: ProductAnalyticsKind,
  tableId?: TableId,
): string {
  const params = new URLSearchParams({ kind });
  if (tableId !== undefined) {
    params.set("table", String(tableId));
  }
  return `/product-analysis/new?${params.toString()}`;
}

export function productAnalysis(
  cardId: CardId,
  { includeSiteUrl = false }: { includeSiteUrl?: boolean } = {},
): string {
  const siteUrl = includeSiteUrl ? MetabaseSettings.get("site-url") : "";
  return `${siteUrl}/product-analysis/${cardId}`;
}
