import type { ComponentType, ReactNode } from "react";

import { definePluginSlot } from "../slot";

export type HttpActionsPlugin = {
  isEnabled: boolean;
  getDataStudioRoutes: (IsAdmin: ComponentType) => ReactNode | null;
};

const getDefaultPluginHttpActions = (): HttpActionsPlugin => ({
  isEnabled: false,
  getDataStudioRoutes: () => null,
});

export const PLUGIN_HTTP_ACTIONS: HttpActionsPlugin = definePluginSlot(
  getDefaultPluginHttpActions,
);
