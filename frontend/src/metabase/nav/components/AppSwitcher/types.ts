import type { IconName } from "metabase-types/api";

type CurrentApp =
  | "main"
  | "admin"
  | "data-studio"
  | "monitor"
  | "embedding-hub"
  | "prototypes";

export type AppSwitcherApp = {
  id: CurrentApp;
  name: string;
  url: string;
  icon: IconName;
};
