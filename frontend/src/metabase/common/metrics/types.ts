import type { ReactNode } from "react";

import type * as LibMetric from "metabase-lib/metric";
import type { Card, CardId, DatabaseId, TableId } from "metabase-types/api";

export interface DimensionWithDefinition {
  dimension: LibMetric.DimensionMetadata;
  definition: LibMetric.MetricDefinition;
}

export type MetricUrlOpts = {
  id: CardId;
  name?: string;
};

export interface MetricUrls {
  about: (opts: MetricUrlOpts) => string;
  overview: (opts: MetricUrlOpts) => string;
  query: (opts: MetricUrlOpts) => string;
  dimensions: (opts: MetricUrlOpts) => string;
  dependencies: (opts: MetricUrlOpts) => string;
  history: (opts: MetricUrlOpts) => string;
  tests?: (opts: MetricUrlOpts) => string;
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
