import { isRootTrashCollection } from "metabase/common/collections/utils";
import { toSkeletonFiller } from "metabase/common/components/Skeletons";
import { isEmbeddingSdk } from "metabase/embedding-sdk/config";
import { getUserName } from "metabase/utils/user";
import {
  type Collection,
  type CollectionId,
  type CollectionItem,
  type CollectionItemModel,
  isCardDisplayType,
} from "metabase-types/api";

import { ALL_MODELS, COLLECTION_PAGE_SIZE } from "./constants";
import type { CollectionHeaderSketch, CollectionItemSketch } from "./types";

const MAX_DESCRIPTION_LENGTH = 160;

type CollectionItemsScopeOptions = {
  models?: CollectionItemModel[];
  showDashboardQuestions?: boolean;
};

export const getCollectionItemsScope = (
  collection: Collection | undefined,
  {
    models = ALL_MODELS,
    showDashboardQuestions = true,
  }: CollectionItemsScopeOptions = {},
) => ({
  models,
  // Dashboard questions are only ever listed in the SDK and in the trash.
  "show-dashboard-questions":
    (isEmbeddingSdk() || isRootTrashCollection(collection)) &&
    showDashboardQuestions,
});

/** What a skeleton needs to draw the collection's header, with no content. */
export function toCollectionHeaderSketch(
  collection: Collection,
  isEditable: boolean,
): CollectionHeaderSketch {
  return {
    name: toSkeletonFiller(collection.name),
    description: collection.description
      ? toSkeletonFiller(collection.description)
      : undefined,
    isEditable,
    canWrite: collection.can_write,
  };
}

/**
 * What a skeleton needs to draw the items as rows, with no content. A skeleton
 * never needs more rows than a page of the collection holds.
 */
export function toCollectionItemSketches(
  items: CollectionItem[],
): CollectionItemSketch[] {
  return items.slice(0, COLLECTION_PAGE_SIZE).map((item) => {
    const lastEditInfo = item["last-edit-info"];

    return {
      model: item.model,
      display: isCardDisplayType(item.display) ? item.display : undefined,
      name: toSkeletonFiller(item.name),
      // Pinned cards show at most a line or two of it
      description: item.description
        ? toSkeletonFiller(item.description.slice(0, MAX_DESCRIPTION_LENGTH))
        : undefined,
      editorName: lastEditInfo
        ? toSkeletonFiller(getUserName(lastEditInfo) ?? "")
        : undefined,
    };
  });
}

type SampleItemSketch = Omit<CollectionItemSketch, "description"> &
  Partial<Pick<CollectionItemSketch, "description">>;

// Typical names, so the skeleton of a collection never seen before has
// realistic line lengths
const SAMPLE_ITEM_SKETCHES: SampleItemSketch[] = [
  {
    model: "card",
    display: "bar",
    name: "Ad spend vs. revenue by quarter",
    editorName: "Maya Chen",
  },
  {
    model: "dataset",
    display: undefined,
    name: "Campaign performance",
    editorName: "Daniel Okafor",
  },
  {
    model: "card",
    display: "line",
    name: "Email open rate by segment",
    editorName: "Priya Natarajan",
  },
  {
    model: "dataset",
    display: undefined,
    name: "Leads",
    editorName: "Maya Chen",
  },
  {
    model: "dashboard",
    display: undefined,
    name: "Marketing KPIs",
    editorName: "Daniel Okafor",
  },
  {
    model: "dashboard",
    display: undefined,
    name: "Paid acquisition overview",
    editorName: "Priya Natarajan",
  },
  {
    model: "card",
    display: "table",
    name: "Top referring domains",
    editorName: "Maya Chen",
  },
  {
    model: "card",
    display: "line",
    name: "Weekly signups by channel",
    editorName: "Daniel Okafor",
  },
];

const SAMPLE_EDITOR_ID = -1;

// Any date will do: one takes about as much room as another
const SAMPLE_TIMESTAMP = "2026-11-18T15:24:00Z";

/**
 * Items to render a skeleton of the items table from: one per sketch, or
 * typical ones when the collection's items aren't remembered. Their ids are
 * negative, so none is mistaken for a real item.
 *
 * Pass the collection they stand in for the items of: a row that looks up its
 * item's collection, like the embedding SDK's archive button, then asks for
 * the one the page loads anyway rather than fetching the root collection.
 */
export function getCollectionSampleItems(
  itemSketches: SampleItemSketch[] = SAMPLE_ITEM_SKETCHES,
  collectionId?: CollectionId,
): CollectionItem[] {
  return itemSketches.map(
    ({ model, display, name, editorName, description }, index) => ({
      id: -(index + 1),
      model,
      display,
      name,
      description: description ?? null,
      collection_id: collectionId,
      "last-edit-info":
        editorName === undefined
          ? undefined
          : {
              id: SAMPLE_EDITOR_ID,
              email: "",
              // The whole name: only its length matters to a skeleton
              first_name: editorName,
              last_name: null,
              timestamp: SAMPLE_TIMESTAMP,
            },
    }),
  );
}
