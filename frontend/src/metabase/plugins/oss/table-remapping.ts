import type { ReactNode } from "react";

import type { State } from "metabase/redux/store";

import { definePluginSlot } from "../slot";

type TableRemappingPlugin = {
  canAccessTableRemappings: (state: State) => boolean;
  getTransformRoutes: () => ReactNode;
};

const getDefaultPluginTableRemapping = (): TableRemappingPlugin => ({
  canAccessTableRemappings: () => false,
  getTransformRoutes: () => null,
});

export const PLUGIN_TABLE_REMAPPING = definePluginSlot(
  getDefaultPluginTableRemapping,
);
