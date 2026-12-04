import _ from "underscore";

import type {
  CardDisplayType,
  CreateProductAnalysisCardRequest,
  ProductAnalysis,
  ProductAnalyticsKind,
  VisualizationSettings,
} from "metabase-types/api";

import type { AnalysisSettingsByKind } from "./analyses/types";
import type { RoleColumnKeys } from "./analysis-state";
import { UNSAVED_SETTING_KEYS } from "./constants";

const ROLE_COLUMN_KEYS = ["columns.person", "columns.timestamp"] as const;

/** What the page saves: the card, without where it goes. */
export type AnalysisCard = Pick<
  CreateProductAnalysisCardRequest,
  "name" | "type" | "visualization_settings" | "product_analysis"
> & { display: CardDisplayType };

type GetProductAnalysisOptions = {
  kind: ProductAnalyticsKind;
  settings: AnalysisSettingsByKind[ProductAnalyticsKind];
  roleColumnKeys: RoleColumnKeys;
};

/** The analysis to save: its kind, its saved settings and its role columns. */
export const getProductAnalysis = ({
  kind,
  settings,
  roleColumnKeys,
}: GetProductAnalysisOptions): ProductAnalysis => {
  const savedSettings = _.omit(settings, ...UNSAVED_SETTING_KEYS);
  return { kind, ...savedSettings, ...roleColumnKeys };
};

type BuildAnalysisCardOptions = {
  name: string;
  productAnalysis: ProductAnalysis;
  display: CardDisplayType;
  vizSettings: VisualizationSettings;
};

/**
 * A card for the analysis. It keeps every setting, and the role columns the
 * analysis was built with, so a change to the table's roles doesn't change it.
 */
export const buildAnalysisCard = ({
  name,
  productAnalysis,
  display,
  vizSettings,
}: BuildAnalysisCardOptions): AnalysisCard => ({
  name,
  type: "product-analysis",
  display,
  visualization_settings: vizSettings,
  product_analysis: productAnalysis,
});

/** A saved analysis's settings, without its kind and role columns. */
export const getSavedSettings = (
  analysis: ProductAnalysis,
): Record<string, unknown> => _.omit(analysis, "kind", ...ROLE_COLUMN_KEYS);

export const getSavedRoleColumnKeys = (
  analysis: ProductAnalysis,
): RoleColumnKeys => _.pick(analysis, ...ROLE_COLUMN_KEYS);
