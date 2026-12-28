import MetabaseSettings from "metabase/utils/settings";
import type { DocumentId } from "metabase-types/api";

import { appendNameSlug } from "./utils";

export function newDocument() {
  return `/document/new`;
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
