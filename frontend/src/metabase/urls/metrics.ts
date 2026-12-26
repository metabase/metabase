import type { CardId, CollectionId } from "metabase-types/api";

import { card as urlForCard } from "./cards";
import type { CardOrSearchResult } from "./models";
import { appendNameSlug } from "./utils";

const METRICS_VIEWER_ROOT = "/explore";

export function metricsViewer(hash?: string): string {
  if (hash) {
    return `${METRICS_VIEWER_ROOT}#${hash}`;
  }
  return METRICS_VIEWER_ROOT;
}

export function exploreMetric(metricId: number): string {
  return `${METRICS_VIEWER_ROOT}?metricId=${metricId}`;
}

export function exploreMeasure(measureId: number): string {
  return `${METRICS_VIEWER_ROOT}?measureId=${measureId}`;
}

export type MetricAboutUrlOpts = {
  id: CardId;
  name?: string;
};

export function metricAbout({ id, name }: MetricAboutUrlOpts): string {
  return `/metric/${appendNameSlug(id, name)}`;
}

export type MetricOverviewUrlOpts = {
  id: CardId;
  name?: string;
};

export function metricOverview({ id, name }: MetricOverviewUrlOpts): string {
  return `/metric/${appendNameSlug(id, name)}/overview`;
}

export type MetricQueryUrlOpts = {
  id: CardId;
  name?: string;
};

export function metricQuery({ id, name }: MetricQueryUrlOpts): string {
  return `/metric/${appendNameSlug(id, name)}/query`;
}

export type MetricDimensionsUrlOpts = {
  id: CardId;
  name?: string;
};

export function metricDimensions({
  id,
  name,
}: MetricDimensionsUrlOpts): string {
  return `/metric/${appendNameSlug(id, name)}/dimensions`;
}

export type MetricDependenciesUrlOpts = {
  id: CardId;
  name?: string;
};

export function metricDependencies({
  id,
  name,
}: MetricDependenciesUrlOpts): string {
  return `/metric/${appendNameSlug(id, name)}/dependencies`;
}

export type MetricHistoryUrlOpts = {
  id: CardId;
  name?: string;
};

export function metricHistory({ id, name }: MetricHistoryUrlOpts): string {
  return `/metric/${appendNameSlug(id, name)}/history`;
}

export function newMetric(
  params: { collectionId?: CollectionId } = {},
): string {
  const searchParams = new URLSearchParams();
  if (params.collectionId != null) {
    searchParams.set("collectionId", String(params.collectionId));
  }
  const queryString = searchParams.toString();
  return `/metric/new${queryString ? `?${queryString}` : ""}`;
}

export function metric(card: CardOrSearchResult): string {
  const id = card.card_id ?? card.id;
  const numericId = typeof id === "number" ? id : parseInt(String(id), 10);
  if (!isNaN(numericId)) {
    return metricAbout({ id: numericId, name: card.name });
  }
  return urlForCard(card);
}

export function metricQuestionUrl(card: CardOrSearchResult): string {
  return urlForCard({ ...card, type: "metric" });
}
