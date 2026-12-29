import type { CardId, WritebackActionId } from "metabase-types/api";

import { modelDetail } from "./models";
import { appendNameSlug } from "./utils";

type ParentModelProps = {
  id: CardId;
  name?: string;
};

export function newAction(parentModel: ParentModelProps) {
  const baseUrl = modelDetail(parentModel, "actions");
  return `${baseUrl}/new`;
}

export type ActionUrlOpts = {
  id: WritebackActionId;
  name?: string;
};

export function action(
  parentModel: ParentModelProps,
  { id, name }: ActionUrlOpts,
) {
  const baseUrl = modelDetail(parentModel, "actions");
  return `${baseUrl}/${appendNameSlug(id, name)}`;
}

export function publicAction(siteUrl: string, uuid: string) {
  return `${siteUrl}/public/action/${uuid}`;
}
