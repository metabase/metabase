import type { ComponentType, ReactNode } from "react";

import { PluginPlaceholder } from "metabase/plugins/components/PluginPlaceholder";
import type { State } from "metabase/redux/store";
import type { RemoteSyncWorktree } from "metabase-types/api";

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

type PluginRemoteSync = {
  isEnabled: boolean;
  SettingsNavItem: ComponentType;
  SettingsPage: ComponentType;
  SettingsModal: ComponentType<RemoteSyncSettingsModalProps>;
  SetupMenuItem: ComponentType<RemoteSyncSetupMenuItemProps>;
  WorktreesNavItem: ComponentType<RemoteSyncWorktreesNavItemProps>;
  getDataStudioRoutes: () => ReactNode;
  AppBarControls: ComponentType;
  getIsCurrentWorktreeReadOnly: (state: State) => boolean;
  getIsRemoteSyncVisible: (state: State) => boolean;
  getCurrentWorktree: (state: State) => RemoteSyncWorktree | null;
};

const getDefaultPluginRemoteSync = (): PluginRemoteSync => ({
  isEnabled: false,
  SettingsNavItem: PluginPlaceholder,
  SettingsPage: PluginPlaceholder,
  SettingsModal: PluginPlaceholder,
  SetupMenuItem: PluginPlaceholder,
  WorktreesNavItem: PluginPlaceholder,
  getDataStudioRoutes: () => null,
  AppBarControls: PluginPlaceholder,
  getIsCurrentWorktreeReadOnly: () => false,
  getIsRemoteSyncVisible: () => false,
  getCurrentWorktree: () => null,
});

export const PLUGIN_REMOTE_SYNC = definePluginSlot(getDefaultPluginRemoteSync);
