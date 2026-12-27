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

export type TransformTableRemappingDatabaseSectionProps = {
  database: Database;
  settingsAvailable?: Record<string, DatabaseLocalSettingAvailability>;
  updateDatabase: (
    database: { id: DatabaseId } & Partial<DatabaseData>,
  ) => Promise<void>;
};

type TransformTableRemappingPlugin = {
  canAccessTransformTableRemappings: (state: State) => boolean;
  getTransformRoutes: () => ReactNode;
  DatabaseSection: ComponentType<TransformTableRemappingDatabaseSectionProps>;
};

const getDefaultPluginTransformTableRemapping =
  (): TransformTableRemappingPlugin => ({
    canAccessTransformTableRemappings: () => false,
    getTransformRoutes: () => null,
    DatabaseSection: PluginPlaceholder,
  });

export const PLUGIN_TRANSFORM_TABLE_REMAPPING = definePluginSlot(
  getDefaultPluginTransformTableRemapping,
);
