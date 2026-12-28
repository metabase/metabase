import { coerceCollectionId } from "metabase/common/collections/utils";
import type { NavbarCollection } from "metabase/nav/types";
import {
  isCollectionPath,
  isDashboardPath,
  isMetricPath,
  isModelPath,
  isProductAnalysisPath,
  isQuestionPath,
} from "metabase/nav/utils";
import { PLUGIN_LIBRARY } from "metabase/plugins";
import * as Urls from "metabase/urls";
import type { ListCollectionItemsRequest } from "metabase-types/api";

import type { SelectedEntity, SelectedItems } from "./types";

type NavbarParams = {
  slug?: string;
  cardId?: string;
};

type SelectedEntityIds = {
  cardId: number | undefined;
  collectionId: number | undefined;
};

type GetSelectedItemsOpts = {
  pathname: string;
  params: NavbarParams;
  card: SelectedEntity | undefined;
  dashboard: SelectedEntity | undefined;
  isCollectionArchived: boolean;
};

function isCardPath(pathname: string): boolean {
  return (
    isQuestionPath(pathname) ||
    isModelPath(pathname) ||
    isMetricPath(pathname) ||
    isProductAnalysisPath(pathname)
  );
}

function usesCardIdParam(pathname: string): boolean {
  return isMetricPath(pathname) || isProductAnalysisPath(pathname);
}

export function getSelectedEntityIds(
  pathname: string,
  { slug, cardId }: NavbarParams,
): SelectedEntityIds {
  return {
    cardId: isCardPath(pathname)
      ? Urls.extractEntityId(usesCardIdParam(pathname) ? cardId : slug)
      : undefined,
    collectionId: isCollectionPath(pathname)
      ? Urls.extractEntityId(slug)
      : undefined,
  };
}

export function getSelectedItems({
  pathname,
  params,
  card,
  dashboard,
  isCollectionArchived,
}: GetSelectedItemsOpts): SelectedItems {
  const isInTrash =
    pathname.startsWith("/trash") ||
    isCollectionArchived ||
    card?.isArchived === true ||
    dashboard?.isArchived === true;

  if (isInTrash) {
    return { collection: { id: "trash", type: "collection" } };
  }
  if (isCollectionPath(pathname)) {
    return {
      collection: {
        id: pathname.startsWith("/collection/users")
          ? "users"
          : Urls.extractCollectionId(params.slug),
        type: "collection",
      },
    };
  }
  if (isDashboardPath(pathname) && dashboard) {
    return {
      dashboard: { id: dashboard.id, type: "dashboard" },
      collection: {
        id: coerceCollectionId(dashboard.collectionId),
        type: "collection",
      },
    };
  }
  if (isCardPath(pathname) && card) {
    return {
      card: { id: card.id, type: "card" },
      collection: {
        id: coerceCollectionId(card.collectionId),
        type: "collection",
      },
    };
  }
  return { nonEntity: { url: pathname, type: "non-entity" } };
}

export function getChildCollectionsRequest(
  parent: NavbarCollection,
): ListCollectionItemsRequest {
  return PLUGIN_LIBRARY.isLibraryCollectionType(parent.type)
    ? { id: parent.id, models: ["collection"], "include-library": true }
    : { id: parent.id, models: ["collection"] };
}
