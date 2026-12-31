import type { ComponentType, ReactNode } from "react";

import { PluginPlaceholder } from "metabase/plugins/components/PluginPlaceholder";
import type { State } from "metabase/redux/store";
import type {
  Database,
  DatabaseData,
  DatabaseId,
  DatabaseLocalSettingAvailability,
} from "metabase-types/api";

import { definePluginSlot } from "../slot";

export type RemoteSyncSettingsModalProps = {
  opened: boolean;
  onClose: () => void;
};

export type RemoteSyncSetupMenuItemProps = {
  isNavbarOpened: boolean;
  onClick: () => void;
};

export type RemoteSyncWorktreesNavItemProps = {
  isNavbarOpened: boolean;
  isSelected: boolean;
};

export type RemoteSyncDatabaseSectionProps = {
  database: Database;
  settingsAvailable?: Record<string, DatabaseLocalSettingAvailability>;
  updateDatabase: (
    database: { id: DatabaseId } & Partial<DatabaseData>,
  ) => Promise<void>;
};

type PluginRemoteSync = {
  isEnabled: boolean;
  SettingsNavItem: ComponentType;
  SettingsPage: ComponentType;
  SettingsModal: ComponentType<RemoteSyncSettingsModalProps>;
  SetupMenuItem: ComponentType<RemoteSyncSetupMenuItemProps>;
  WorktreesNavItem: ComponentType<RemoteSyncWorktreesNavItemProps>;
  DatabaseSection: ComponentType<RemoteSyncDatabaseSectionProps>;
  getDataStudioRoutes: () => ReactNode;
  getTransformRoutes: () => ReactNode;
  canAccessTableRemappings: (state: State) => boolean;
  AppBarControls: ComponentType;
};

const getDefaultPluginRemoteSync = (): PluginRemoteSync => ({
  isEnabled: false,
  SettingsNavItem: PluginPlaceholder,
  SettingsPage: PluginPlaceholder,
  SettingsModal: PluginPlaceholder,
  SetupMenuItem: PluginPlaceholder,
  WorktreesNavItem: PluginPlaceholder,
  DatabaseSection: PluginPlaceholder,
  getDataStudioRoutes: () => null,
  getTransformRoutes: () => null,
  canAccessTableRemappings: () => false,
  AppBarControls: PluginPlaceholder,
});

export const PLUGIN_REMOTE_SYNC = definePluginSlot(getDefaultPluginRemoteSync);
