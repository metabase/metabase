import type { ComponentType, ReactNode } from "react";

import { PluginPlaceholder } from "metabase/plugins/components/PluginPlaceholder";
import type {
  DataApp,
  HttpAction,
  HttpActionListItem,
  IconName,
} from "metabase-types/api";

import { definePluginSlot } from "../slot";

/** How the Data actions tree shows an HTTP action's row. */
export type HttpActionRowDecoration = {
  icon: IconName;
  /** After the name. */
  badge: ReactNode;
  /** Without the Data apps feature: no link, no checkbox. */
  isLocked: boolean;
};

const LOCKED_HTTP_ACTION_ROW: HttpActionRowDecoration = {
  icon: "lock",
  badge: null,
  isLocked: true,
};

export type DataAppsPlugin = {
  isEnabled: boolean;
  getRoutes: (IsAdmin: ComponentType) => ReactNode | null;
  getDataStudioRoutes: (IsAdmin: ComponentType) => ReactNode | null;
  /** The routes under `/data-studio/services`: the services of HTTP actions, with their secrets and variables. */
  getServiceRoutes: (IsAdmin: ComponentType) => ReactNode | null;
  /** The page of a saved HTTP action, at its Data actions URL. */
  HttpActionPage: ComponentType<{
    action: HttpAction;
    tab: string | undefined;
  }> | null;
  decorateHttpActionRow: (
    action: HttpActionListItem,
  ) => HttpActionRowDecoration;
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
  getServiceRoutes: () => null,
  HttpActionPage: null,
  decorateHttpActionRow: () => LOCKED_HTTP_ACTION_ROW,
  MainNavbarSection: PluginPlaceholder,
  EmbedDataAppPicker: PluginPlaceholder,
  useDataApps: () => ({ data: undefined, isLoading: false }),
});

export const PLUGIN_DATA_APPS: DataAppsPlugin = definePluginSlot(
  getDefaultPluginDataApps,
);
