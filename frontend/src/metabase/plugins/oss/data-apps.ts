import type { ComponentType, ReactNode } from "react";

import { PluginPlaceholder } from "metabase/plugins/components/PluginPlaceholder";
import type { DataApp } from "metabase-types/api";

import { definePluginSlot } from "../slot";

export type DataAppsPlugin = {
  isEnabled: boolean;
  getRoutes: (IsAdmin: ComponentType) => ReactNode | null;
  getDataStudioRoutes: (IsAdmin: ComponentType) => ReactNode | null;
  /** The Data actions routes of HTTP actions that aren't an action's own page: the Identity tab. */
  getDataActionRoutes: (IsAdmin: ComponentType) => ReactNode | null;
  /** The routes under `/data-studio/services`: the services of HTTP actions, with their secrets and variables. */
  getServiceRoutes: (IsAdmin: ComponentType) => ReactNode | null;
  EmbedDataAppPicker: ComponentType<{
    value: string | null;
    onChange: (path: string) => void;
  }>;
  MainNavbarSection: ComponentType<{
    dataApps: DataApp[];
    onItemSelect: () => void;
  }>;
  /**
   * The data apps the user can read. `data` is undefined until the list loads, and always without the data apps
   * feature. With `skip`, or without the feature, it sends no request.
   */
  useDataApps: (options: { skip: boolean }) => {
    data?: DataApp[];
    isLoading: boolean;
    error?: unknown;
  };
};

const getDefaultPluginDataApps = (): DataAppsPlugin => ({
  isEnabled: false,
  getRoutes: () => null,
  getDataStudioRoutes: () => null,
  getDataActionRoutes: () => null,
  getServiceRoutes: () => null,
  MainNavbarSection: PluginPlaceholder,
  EmbedDataAppPicker: PluginPlaceholder,
  useDataApps: () => ({ data: undefined, isLoading: false }),
});

export const PLUGIN_DATA_APPS: DataAppsPlugin = definePluginSlot(
  getDefaultPluginDataApps,
);
