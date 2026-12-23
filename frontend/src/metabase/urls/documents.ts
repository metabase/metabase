import MetabaseSettings from "metabase/utils/settings";
import type { CollectionId, Document } from "metabase-types/api";

export function newDocument(
  params: { collectionId?: CollectionId } = {},
): string {
  const searchParams = new URLSearchParams();
  if (params.collectionId !== undefined) {
    searchParams.set("collectionId", String(params.collectionId));
  }
  const queryString = searchParams.toString();
  return `/document/new${queryString ? `?${queryString}` : ""}`;
}

export function document(document: Pick<Document, "id">) {
  return `/document/${document.id}`;
}

export function publicDocument(uuid: string) {
  const siteUrl = MetabaseSettings.get("site-url");
  return `${siteUrl}/public/document/${uuid}`;
}

export function documentWithAnchor(
  document: Pick<Document, "id">,
  blockId: string,
) {
  const siteUrl = MetabaseSettings.get("site-url");
  return `${siteUrl}/document/${document.id}#${blockId}`;
}
