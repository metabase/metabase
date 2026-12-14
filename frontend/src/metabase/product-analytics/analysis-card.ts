import type {
  CardDisplayType,
  CreateProductAnalysisCardRequest,
  JsProductAnalysis,
  VisualizationSettings,
} from "metabase-types/api";

/** What the page saves: the card, without where it goes. */
export type AnalysisCard = Pick<
  CreateProductAnalysisCardRequest,
  "name" | "type" | "visualization_settings" | "product_analysis"
> & { display: CardDisplayType };

type BuildAnalysisCardOptions = {
  name: string;
  productAnalysis: JsProductAnalysis;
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
