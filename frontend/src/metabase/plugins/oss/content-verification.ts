import type { State } from "metabase/redux/store";
import type { CollectionEssentials } from "metabase-types/api";

import { definePluginSlot } from "../slot";

export type ModelFilterControlsProps = any;
export type ModelFilterSettings = {
  verified: boolean;
};

export type MetricFilterControlsProps = any;
export type MetricFilterSettings = {
  verified: boolean;
};

const defaultModelFilterSettings: ModelFilterSettings = { verified: false };
const defaultMetricFilterSettings: MetricFilterSettings = { verified: false };

const getDefaultPluginContentVerification = () => ({
  contentVerificationEnabled: false,
  sortCollectionsByVerification: (
    _a: CollectionEssentials,
    _b: CollectionEssentials,
  ) => 0,

  ModelFilterControls: (_props: ModelFilterControlsProps) => null,
  getDefaultModelFilters: (_state: State): ModelFilterSettings =>
    defaultModelFilterSettings,

  getDefaultMetricFilters: (_state: State): MetricFilterSettings =>
    defaultMetricFilterSettings,
  MetricFilterControls: (_props: MetricFilterControlsProps) => null,
});

export const PLUGIN_CONTENT_VERIFICATION = definePluginSlot(
  getDefaultPluginContentVerification,
);
