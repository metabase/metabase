import type { ReactNode } from "react";

import type * as LibMetric from "metabase-lib/metric";
import type { Card, CardId, DatabaseId, TableId } from "metabase-types/api";

export interface DimensionWithDefinition {
  dimension: LibMetric.DimensionMetadata;
  definition: LibMetric.MetricDefinition;
}

export interface MetricUrls {
  about: (cardId: CardId) => string;
  overview: (cardId: CardId) => string;
  query: (cardId: CardId) => string;
  dimensions: (cardId: CardId) => string;
  dependencies: (cardId: CardId) => string;
  /** Only where the Metric tree prototype tab is shown. */
  metricTree?: (cardId: CardId) => string;
  /** Where the floating bar picks the definition prototype, which can hide Dimensions. */
  hasDefinitionPrototypes?: boolean;
  history: (cardId: CardId) => string;
  tests?: (cardId: CardId) => string;
  database?: (databaseId: DatabaseId) => string;
  table?: (databaseId: DatabaseId, tableId: TableId) => string;
}

export type MetricPageParams = {
  cardId: string;
};

export interface MetricPageProps {
  urls?: MetricUrls;
  renderBreadcrumbs?: (card: Card) => ReactNode;
  showAppSwitcher?: boolean;
  showDataStudioLink?: boolean;
}
