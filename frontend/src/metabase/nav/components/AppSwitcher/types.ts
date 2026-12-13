import type { IconName } from "metabase-types/api";

export type CurrentApp =
  | "main"
  | "admin"
  | "data-studio"
  | "monitor"
  | "embedding-hub";

export type AppSwitcherApp = {
  id: CurrentApp;
  name: string;
  url: string;
  icon: IconName;
};
