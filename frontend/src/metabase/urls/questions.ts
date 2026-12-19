/* eslint-disable @typescript-eslint/no-unsafe-argument -- FIXME: any-typed values */
import slugg from "slugg";

import MetabaseSettings from "metabase/utils/settings";
import type Question from "metabase-lib/v1/Question";
import type {
  CardId,
  Card as SavedCard,
  TableId,
  UnsavedCard,
} from "metabase-types/api";
import type { EntityToken } from "metabase-types/api/entity";

import { type CardUrlBuilderParams, card as urlForCard } from "./cards";
import { appendSlug } from "./utils";

type QuestionUrlBuilderOpts = {
  originalQuestion?: Question;
  query?: Record<string, any>;
  creationType?: string;
};

export function question(
  question: Question,
  { originalQuestion, query, creationType }: QuestionUrlBuilderOpts = {},
) {
  const isDirty =
    originalQuestion != null && question.isDirtyComparedTo(originalQuestion);

  return urlForCard(question.cardWithNormalizedQuery(), {
    query,
    creationType,
    parameterValues: question._parameterValues,
    includeDisplayIsLocked: true,
    // dirty questions should always render as unsaved
    forceUnsaved: isDirty,
  });
}

export function serializedQuestion(
  card: SavedCard | UnsavedCard,
  opts: Omit<CardUrlBuilderParams, "forceUnsaved"> = {},
) {
  return urlForCard(card, { ...opts, forceUnsaved: true });
}

type NewQuestionUrlBuilderOpts = {
  mode?: "view" | "notebook" | "query";
  creationType?: string;
  objectId?: number | string;
};

export function newQuestion(
  draft: Question,
  { mode, creationType, objectId }: NewQuestionUrlBuilderOpts = {},
) {
  const url = question(draft, {
    creationType,
    query: objectId === undefined ? {} : { objectId },
  });
  const type = draft.type();

  if (mode) {
    const pathType = type === "metric" ? "question" : type;
    return url.replace(/^\/(question|model|metric)/, `/${pathType}\/${mode}`);
  }

  return url;
}

export function askQuestion() {
  return "/question/ask";
}

export function publicQuestion({
  uuid,
  type = null,
  query,
  includeSiteUrl = true,
}: {
  uuid: string;
  type?: string | null;
  query?: string;
  includeSiteUrl?: boolean;
}) {
  const siteUrl = includeSiteUrl ? MetabaseSettings.get("site-url") : "";
  const searchQuery = query ? `?${query}` : "";
  return (
    `${siteUrl}/public/question/${uuid}` +
    (type ? `.${type}` : "") +
    searchQuery
  );
}

export function embedCard(token: EntityToken, type: string | null = null) {
  return `/embed/question/${token}` + (type ? `.${type}` : ``);
}

export function tableRowsQuery(
  databaseId: number | string,
  tableId: number | string,
  metricId?: number | string,
  segmentId?: number | string,
) {
  let query = `?db=${databaseId}&table=${tableId}`;

  if (metricId) {
    query += `&metric=${metricId}`;
  }

  if (segmentId) {
    query += `&segment=${segmentId}`;
  }

  // QB parses this querystring-in-hash to build an ad-hoc question — confusing, but load-bearing.
  return `/question#${query}`;
}

/**
 * Canonical, human-readable URL for viewing a table as an ad-hoc question,
 * e.g. `/table/2-orders`. This is the entry URL only: the QB falls back to the
 * `/question#<hash>` form (see {@link question}) as soon as the question is
 * edited away from the table's pristine default.
 *
 * Only concrete (numeric) table ids are supported — the `/table/:slug` route
 * parses ids via {@link extractEntityId}.
 */
export function table({ id, name }: { id: TableId; name?: string | null }) {
  return appendSlug(`/table/${id}`, name ? slugg(name) : undefined);
}

// PROTOTYPE: the home page of a published table.
export function publishedTable({
  id,
  name,
}: {
  id: TableId;
  name?: string | null;
}) {
  return appendSlug(`/data/${id}`, name ? slugg(name) : undefined);
}

export function xrayModel(id: CardId) {
  return `/auto/dashboard/model/${id}`;
}
