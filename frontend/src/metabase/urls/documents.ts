import MetabaseSettings from "metabase/utils/settings";
import type { CollectionId, DocumentId } from "metabase-types/api";

import { appendNameSlug } from "./utils";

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

export type DocumentUrlOpts = {
  id: DocumentId;
  name?: string;
};

export function document({ id, name }: DocumentUrlOpts) {
  return `/document/${appendNameSlug(id, name)}`;
}

export function publicDocument(uuid: string) {
  const siteUrl = MetabaseSettings.get("site-url");
  return `${siteUrl}/public/document/${uuid}`;
}

export type DocumentWithAnchorUrlOpts = {
  id: DocumentId;
  name?: string;
};

export function documentWithAnchor(
  { id, name }: DocumentWithAnchorUrlOpts,
  blockId: string,
) {
  const siteUrl = MetabaseSettings.get("site-url");
  return `${siteUrl}${document({ id, name })}#${blockId}`;
}
