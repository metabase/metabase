import type { DataApp, HttpAction } from "metabase-types/api";

export type HttpActionRow = {
  id: HttpAction["id"];
  name: string;
  typeLabel: string;
  requestLabel: string;
  action: HttpAction;
  /** The data apps that list the action in their allowed actions. */
  apps: DataApp[];
};
