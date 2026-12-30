import type { CardId, WritebackActionId } from "metabase-types/api";

import { appendNameSlug } from "./utils";

/**
 * Canonical data-app URLs. `DATA_APP_URL_SEGMENT` is the single source of
 * truth for the `apps` path segment; the page, admin, and iframe-embed URLs
 * all derive from it, so renaming the route is a one-line change here.
 */
export const DATA_APP_URL_SEGMENT = "apps";

/** User-facing page route: `/apps/:slug`. */
export const DATA_APP_ROOT_URL = `/${DATA_APP_URL_SEGMENT}`;

/**
 * Prefix the BE serves the internal data-app iframe entrypoint at:
 * `/embed/apps`. The host builds the iframe `src` and mirrors its URL from
 * this; the SDK bundle's router reads it to auto-detect its basename.
 */
export const DATA_APP_EMBED_PREFIX = `/embed/${DATA_APP_URL_SEGMENT}`;

export function dataApp(slug: string) {
  return `${DATA_APP_ROOT_URL}/${encodeURIComponent(slug)}`;
}

export const DATA_APPS_GUIDE_URL_SEGMENT = "data-apps";

/** In-app guide to building a data app: `/data-apps`. */
export function dataAppsGuide() {
  return `/${DATA_APPS_GUIDE_URL_SEGMENT}`;
}

export function dataStudioDataApps() {
  return `/data-studio/${DATA_APP_URL_SEGMENT}`;
}

export function dataStudioDataApp(slug: string) {
  return `${dataStudioDataApps()}/${encodeURIComponent(slug)}`;
}

export function dataStudioDataAppQuestions(slug: string) {
  return `${dataStudioDataApp(slug)}/questions`;
}

export function dataStudioDataAppActions(slug: string) {
  return `${dataStudioDataApp(slug)}/actions`;
}

export type DataStudioDataAppQuestionUrlOpts = {
  id: CardId;
  name?: string;
};

export function dataStudioDataAppQuestion(
  slug: string,
  { id, name }: DataStudioDataAppQuestionUrlOpts,
) {
  return `${dataStudioDataAppQuestions(slug)}/${appendNameSlug(id, name)}`;
}

export type DataStudioDataAppQuestionDependenciesUrlOpts = {
  id: CardId;
  name?: string;
};

export function dataStudioDataAppQuestionDependencies(
  slug: string,
  { id, name }: DataStudioDataAppQuestionDependenciesUrlOpts,
) {
  return `${dataStudioDataAppQuestion(slug, { id, name })}/dependencies`;
}

export function dataStudioDataAppPermissions(slug: string) {
  return `${dataStudioDataApp(slug)}/permissions`;
}

export type DataStudioDataAppActionUrlOpts = {
  id: WritebackActionId;
  name?: string;
};

export function dataStudioDataAppAction(
  slug: string,
  { id, name }: DataStudioDataAppActionUrlOpts,
) {
  return `${dataStudioDataAppActions(slug)}/${appendNameSlug(id, name)}`;
}

export type DataStudioDataAppActionFieldsUrlOpts = {
  id: WritebackActionId;
  name?: string;
};

export function dataStudioDataAppActionFields(
  slug: string,
  { id, name }: DataStudioDataAppActionFieldsUrlOpts,
  fieldId?: string,
) {
  const fieldsUrl = `${dataStudioDataAppAction(slug, { id, name })}/fields`;
  return fieldId != null
    ? `${fieldsUrl}/${encodeURIComponent(fieldId)}`
    : fieldsUrl;
}

export type DataStudioDataAppActionDependenciesUrlOpts = {
  id: WritebackActionId;
  name?: string;
};

export function dataStudioDataAppActionDependencies(
  slug: string,
  { id, name }: DataStudioDataAppActionDependenciesUrlOpts,
) {
  return `${dataStudioDataAppAction(slug, { id, name })}/dependencies`;
}
