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

export type MetricAboutOpts = {
  id: CardId;
  name?: string;
};

export function metricAbout({ id, name }: MetricAboutOpts): string {
  return `/metric/${appendNameSlug(id, name)}`;
}

export type MetricOverviewOpts = {
  id: CardId;
  name?: string;
};

export function metricOverview({ id, name }: MetricOverviewOpts): string {
  return `/metric/${appendNameSlug(id, name)}/overview`;
}

export type MetricQueryOpts = {
  id: CardId;
  name?: string;
};

export function metricQuery({ id, name }: MetricQueryOpts): string {
  return `/metric/${appendNameSlug(id, name)}/query`;
}

export type MetricDimensionsOpts = {
  id: CardId;
  name?: string;
};

export function metricDimensions({ id, name }: MetricDimensionsOpts): string {
  return `/metric/${appendNameSlug(id, name)}/dimensions`;
}

export type MetricDependenciesOpts = {
  id: CardId;
  name?: string;
};

export function metricDependencies({
  id,
  name,
}: MetricDependenciesOpts): string {
  return `/metric/${appendNameSlug(id, name)}/dependencies`;
}

export type MetricHistoryOpts = {
  id: CardId;
  name?: string;
};

export function metricHistory({ id, name }: MetricHistoryOpts): string {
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
