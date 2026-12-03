import type { State } from "metabase/redux/store";
import type { CollectionEssentials } from "metabase-types/api";

import { definePluginSlot } from "../slot";

export type ModelFilterControlsProps = any;
export type ModelFilterSettings = {
  curated: boolean;
};

export type MetricFilterControlsProps = any;
export type MetricFilterSettings = {
  curated: boolean;
};

const getDefaultPluginContentVerification = () => ({
  contentVerificationEnabled: false,
  curatedSearchEnabled: false,
  sortCollectionsByVerification: (
    _a: CollectionEssentials,
    _b: CollectionEssentials,
  ) => 0,

  ModelFilterControls: (_props: ModelFilterControlsProps) => null,
  getDefaultModelFilters: (_state: State): ModelFilterSettings => ({
    curated: false,
  }),

  getDefaultMetricFilters: (_state: State): MetricFilterSettings => ({
    curated: false,
  }),
  MetricFilterControls: (_props: MetricFilterControlsProps) => null,
});

export const PLUGIN_CONTENT_VERIFICATION = definePluginSlot(
  getDefaultPluginContentVerification,
);
