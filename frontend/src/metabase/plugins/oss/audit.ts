import type { ComponentType, ReactNode } from "react";

import { PluginPlaceholder } from "metabase/plugins/components/PluginPlaceholder";
import type { IconProps } from "metabase/ui";
import type Question from "metabase-lib/v1/Question";
import type {
  Card,
  Collection,
  CollectionId,
  Dashboard,
  Database as DatabaseType,
  IconName,
} from "metabase-types/api";

import { definePluginSlot } from "../slot";

export type InsightsLinkProps =
  | {
      question: Pick<Question, "id" | "collection">;
      dashboard?: never;
    }
  | {
      question?: never;
      dashboard: Pick<Dashboard, "id" | "collection">;
    };

export interface InsightsMenuItemProps {
  card: Pick<Card, "id" | "collection">;
  label?: string;
  iconName?: IconName;
  withDivider?: boolean;
}

export type CollectionInstanceAnalyticsIconProps = Omit<
  IconProps,
  "name" | "tooltip"
> & {
  collection: Collection;
  entity:
    | "collection"
    | "question"
    | "model"
    | "dashboard"
    | "metric"
    | "product-analysis";
};

type UseGetDefaultCollectionId = (
  sourceCollectionId?: CollectionId | null,
  options?: { disabled?: boolean },
) => CollectionId | null;

type AuditPlugin = {
  isEnabled: boolean;
  isAuditDb: (db: DatabaseType) => boolean;
  InsightsLink: ComponentType<InsightsLinkProps>;
  InsightsMenuItem: ComponentType<InsightsMenuItemProps>;
  AnalyticsExportStatus: ComponentType;
  CollectionExportAnalytics: ComponentType;
  isAiAuditingEnabled: boolean;
  getAiAuditingRoutes: () => ReactNode;
  CollectionInstanceAnalyticsIcon: ComponentType<CollectionInstanceAnalyticsIconProps>;
  useGetDefaultCollectionId: UseGetDefaultCollectionId | null;
};

const getDefaultPluginAudit = (): AuditPlugin => ({
  isEnabled: false,
  isAuditDb: (_db) => false,
  InsightsLink: PluginPlaceholder,
  InsightsMenuItem: PluginPlaceholder,
  AnalyticsExportStatus: PluginPlaceholder,
  CollectionExportAnalytics: PluginPlaceholder,
  isAiAuditingEnabled: false,
  getAiAuditingRoutes: () => null,
  CollectionInstanceAnalyticsIcon: PluginPlaceholder,
  useGetDefaultCollectionId: null,
});

export const PLUGIN_AUDIT = definePluginSlot(getDefaultPluginAudit);
