import type { ReactNode } from "react";

import type { State } from "metabase/redux/store";

import { definePluginSlot } from "../slot";

type TransformTableRemappingPlugin = {
  canAccessTransformTableRemappings: (state: State) => boolean;
  getTransformRoutes: () => ReactNode;
};

const getDefaultPluginTransformTableRemapping =
  (): TransformTableRemappingPlugin => ({
    canAccessTransformTableRemappings: () => false,
    getTransformRoutes: () => null,
  });

export const PLUGIN_TRANSFORM_TABLE_REMAPPING = definePluginSlot(
  getDefaultPluginTransformTableRemapping,
);
