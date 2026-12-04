import type { ComponentType, ReactElement } from "react";

import { PluginPlaceholder } from "metabase/plugins/components/PluginPlaceholder";
import type { IconProps } from "metabase/ui";
import type Question from "metabase-lib/v1/Question";
import type {
  Card,
  Dashboard,
  MetabotInfo,
  ModerationReview,
} from "metabase-types/api";

import { definePluginSlot } from "../slot";

export type ModelFilterSettings = {
  verified?: boolean;
};

export type ModelFilterControlsProps = {
  modelFilters: ModelFilterSettings;
  setModelFilters: (settings: ModelFilterSettings) => void;
};

export type MetricFilterSettings = {
  verified?: boolean;
};

export type MetricFilterControlsProps = {
  metricFilters: MetricFilterSettings;
  setMetricFilters: (settings: MetricFilterSettings) => void;
};

export type EntityModerationIconProps = {
  moderationReviews?: ModerationReview[];
};

export type ModerationReviewTextForQuestionProps = {
  question: Question;
};

export type ModerationReviewTextForDashboardProps = {
  dashboard: Dashboard;
};

export type ModerationStatusIconProps = {
  status: string | null | undefined;
  filled?: boolean;
} & Partial<IconProps>;

export type MetabotVerifiedContentConfigurationPaneProps = {
  metabot: MetabotInfo;
};

type PluginContentVerification = {
  isEnabled: boolean;
  EntityModerationIcon: ComponentType<EntityModerationIconProps>;
  ModerationReviewTextForQuestion: ComponentType<ModerationReviewTextForQuestionProps>;
  ModerationReviewTextForDashboard: ComponentType<ModerationReviewTextForDashboardProps>;
  ModerationStatusIcon: ComponentType<ModerationStatusIconProps>;
  MetabotVerifiedContentConfigurationPane: ComponentType<MetabotVerifiedContentConfigurationPaneProps>;
  ModelFilterControls: ComponentType<ModelFilterControlsProps>;
  MetricFilterControls: ComponentType<MetricFilterControlsProps>;
  useCardMenuItems: (card: Card, reload?: () => void) => ReactElement[];
  useDashboardMenuItems: (
    dashboard: Dashboard,
    reload?: () => void,
  ) => ReactElement[];
};

const getDefaultPluginContentVerification = (): PluginContentVerification => ({
  isEnabled: false,
  EntityModerationIcon: PluginPlaceholder,
  ModerationReviewTextForQuestion: PluginPlaceholder,
  ModerationReviewTextForDashboard: PluginPlaceholder,
  ModerationStatusIcon: PluginPlaceholder,
  MetabotVerifiedContentConfigurationPane: PluginPlaceholder,
  ModelFilterControls: PluginPlaceholder,
  MetricFilterControls: PluginPlaceholder,
  useCardMenuItems: () => [],
  useDashboardMenuItems: () => [],
});

export const PLUGIN_CONTENT_VERIFICATION = definePluginSlot(
  getDefaultPluginContentVerification,
);
