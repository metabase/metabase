import type { ComponentType, ReactNode } from "react";

import { PluginPlaceholder } from "metabase/plugins/components/PluginPlaceholder";
import type { State } from "metabase/redux/store";
import type { RemoteSyncWorktree } from "metabase-types/api";

import { definePluginSlot } from "../slot";

export type RemoteSyncOpts = {
  isRemoteSyncEnabled: boolean;
};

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
  getCurrentWorktree: (state: State) => RemoteSyncWorktree | null;
  getIsCurrentWorktreeReadOnly: (state: State) => boolean;
  getIsSyncUiVisible: (state: State) => boolean;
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
  getCurrentWorktree: () => null,
  getIsCurrentWorktreeReadOnly: () => false,
  getIsSyncUiVisible: () => false,
});

export const PLUGIN_REMOTE_SYNC = definePluginSlot(getDefaultPluginRemoteSync);
