import type { ReactElement, ReactNode } from "react";

import type { Collection } from "metabase-types/api";

import { definePluginSlot } from "../slot";

type PluginCollectionCleanup = {
  isEnabled: boolean;
  useGetCleanUpMenuItems: (collection: Collection) => {
    menuItems: ReactElement[];
  };
  getCleanUpRoutes: () => ReactNode;
};

const getDefaultPluginCollectionCleanup = (): PluginCollectionCleanup => ({
  isEnabled: false,
  useGetCleanUpMenuItems: () => ({ menuItems: [] }),
  getCleanUpRoutes: () => null,
});

export const PLUGIN_COLLECTION_CLEANUP = definePluginSlot(
  getDefaultPluginCollectionCleanup,
);
