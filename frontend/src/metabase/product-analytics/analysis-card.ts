import _ from "underscore";

import type {
  CardDisplayType,
  CommonProductAnalysis,
  CreateProductAnalysisCardRequest,
  ProductAnalysis,
  ProductAnalyticsKind,
  VisualizationSettings,
} from "metabase-types/api";

import { getAnalysisConfig } from "./analyses/config";
import type {
  AnalysisSettingsByKind,
  CommonSettings,
  ProductAnalysisByKind,
} from "./analyses/types";

/** What the page saves: the card, without where it goes. */
export type AnalysisCard = Pick<
  CreateProductAnalysisCardRequest,
  "name" | "type" | "visualization_settings" | "product_analysis"
> & { display: CardDisplayType };

type GetProductAnalysisOptions<K extends ProductAnalyticsKind> = {
  kind: K;
  settings: AnalysisSettingsByKind[K];
};

// Key by key, so that a setting every kind saves can't be left out, and one
// that isn't saved, like the drill, can't get in.
const getCommonProductAnalysis = (
  settings: CommonSettings,
): CommonProductAnalysis => ({
  base_query: settings.base_query,
  date_range: settings.date_range,
  granularity: settings.granularity,
  "columns.person": settings["columns.person"],
  "columns.timestamp": settings["columns.timestamp"],
  "display.settings": settings["display.settings"],
  "display.colors": settings["display.colors"],
});

/** The analysis to save: its kind and its saved settings. */
export const getProductAnalysis = <K extends ProductAnalyticsKind>({
  kind,
  settings,
}: GetProductAnalysisOptions<K>): ProductAnalysisByKind[K] =>
  getAnalysisConfig(kind).getProductAnalysis(
    settings,
    getCommonProductAnalysis(settings),
  );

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
