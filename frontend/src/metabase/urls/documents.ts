import MetabaseSettings from "metabase/utils/settings";
import type { DocumentId } from "metabase-types/api";

import { appendNameSlug } from "./utils";

export function newDocument() {
  return `/document/new`;
}

export type DocumentOpts = {
  id: DocumentId;
  name?: string;
};

export function document({ id, name }: DocumentOpts) {
  return `/document/${appendNameSlug(id, name)}`;
}

export function publicDocument(uuid: string) {
  const siteUrl = MetabaseSettings.get("site-url");
  return `${siteUrl}/public/document/${uuid}`;
}

export type DocumentWithAnchorOpts = {
  id: DocumentId;
  name?: string;
};

export function documentWithAnchor(
  { id, name }: DocumentWithAnchorOpts,
  blockId: string,
) {
  const siteUrl = MetabaseSettings.get("site-url");
  return `${siteUrl}${document({ id, name })}#${blockId}`;
}

export type DocumentCommentsOpts = {
  id: DocumentId;
  name?: string;
};

export function documentComments({ id, name }: DocumentCommentsOpts) {
  return `${document({ id, name })}/comments/all`;
}
