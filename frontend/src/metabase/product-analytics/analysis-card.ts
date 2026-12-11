import _ from "underscore";

import type {
  CardDisplayType,
  CreateProductAnalysisCardRequest,
  ProductAnalysis,
  ProductAnalyticsKind,
  VisualizationSettings,
} from "metabase-types/api";

import type { AnalysisSettingsByKind } from "./analyses/types";
import { UNSAVED_SETTING_KEYS } from "./constants";

/** What the page saves: the card, without where it goes. */
export type AnalysisCard = Pick<
  CreateProductAnalysisCardRequest,
  "name" | "type" | "visualization_settings" | "product_analysis"
> & { display: CardDisplayType };

type GetProductAnalysisOptions = {
  kind: ProductAnalyticsKind;
  settings: AnalysisSettingsByKind[ProductAnalyticsKind];
};

/** The analysis to save: its kind and its saved settings. */
export const getProductAnalysis = ({
  kind,
  settings,
}: GetProductAnalysisOptions): ProductAnalysis => {
  const savedSettings = _.omit(settings, ...UNSAVED_SETTING_KEYS);
  return { kind, ...savedSettings };
};

type BuildAnalysisCardOptions = {
  name: string;
  productAnalysis: ProductAnalysis;
  display: CardDisplayType;
  vizSettings: VisualizationSettings;
};

/**
 * A card for the analysis. It keeps every setting, including the role
 * columns, so a change to the table's roles doesn't change it.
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

/** A saved analysis's settings, without its kind. */
export const getSavedSettings = (
  analysis: ProductAnalysis,
): Record<string, unknown> => _.omit(analysis, "kind");
