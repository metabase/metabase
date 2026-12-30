import type { ComponentType, HTMLAttributes } from "react";

import { PluginPlaceholder } from "metabase/plugins/components/PluginPlaceholder";
import type { IconProps } from "metabase/ui";
import type { Collection } from "metabase-types/api";

import { definePluginSlot } from "../slot";

export type CollectionAuthorityLevelIconProps = Omit<
  IconProps,
  "name" | "tooltip"
> & {
  collection: Pick<Collection, "authority_level">;
  tooltip?: "default" | "belonging";
  archived?: boolean;
};

export type FormCollectionAuthorityLevelPickerProps =
  HTMLAttributes<HTMLDivElement> & {
    name: string;
    title?: string;
  };

export type CollectionAuthorityLevelDisplayProps = {
  collection: Collection;
};

type PluginOfficialCollections = {
  isEnabled: boolean;
  CollectionAuthorityLevelIcon: ComponentType<CollectionAuthorityLevelIconProps>;
  FormCollectionAuthorityLevelPicker: ComponentType<FormCollectionAuthorityLevelPickerProps>;
  CollectionAuthorityLevelDisplay: ComponentType<CollectionAuthorityLevelDisplayProps>;
};

const getDefaultPluginOfficialCollections = (): PluginOfficialCollections => ({
  isEnabled: false,
  CollectionAuthorityLevelIcon: PluginPlaceholder,
  FormCollectionAuthorityLevelPicker: PluginPlaceholder,
  CollectionAuthorityLevelDisplay: PluginPlaceholder,
});

export const PLUGIN_OFFICIAL_COLLECTIONS = definePluginSlot(
  getDefaultPluginOfficialCollections,
);
