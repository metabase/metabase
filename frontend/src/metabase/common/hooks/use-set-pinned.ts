import { useCallback } from "react";
import { match } from "ts-pattern";

import {
  useUpdateCardMutation,
  useUpdateDashboardMutation,
  useUpdateDocumentMutation,
  useUpdateExplorationMutation,
} from "metabase/api";
import type {
  Card,
  Collection,
  CollectionItem,
  Dashboard,
  Document,
  Exploration,
} from "metabase-types/api";

type Pinnable<M extends string, T extends { id: unknown }> = {
  model: M;
  id: T["id"];
};

export type PinnableItem =
  | Pinnable<"card", Card>
  | Pinnable<"dataset", Card>
  | Pinnable<"metric", Card>
  | Pinnable<"product-analysis", Card>
  | Pinnable<"dashboard", Dashboard>
  | Pinnable<"document", Document>
  | Pinnable<"exploration", Exploration>;

export type PinnableModel = PinnableItem["model"];

const PINNABLE_MODELS = new Set<PinnableModel>([
  "card",
  "dataset",
  "metric",
  "product-analysis",
  "dashboard",
  "document",
  "exploration",
]);

export function isPinnable<T extends { model: string }>(
  item: T,
): item is T & { model: PinnableModel } {
  // Unjustified type cast. FIXME
  return PINNABLE_MODELS.has(item.model as PinnableModel);
}

export function canPinItem(item: CollectionItem, collection?: Collection) {
  return !!collection?.can_write && isPinnable(item) && !item.archived;
}

function toCollectionPosition(pinned: boolean | number): number | null {
  if (typeof pinned === "number") {
    return pinned;
  }
  return pinned ? 1 : null;
}

export function useSetPinned() {
  const [updateCard] = useUpdateCardMutation();
  const [updateDashboard] = useUpdateDashboardMutation();
  const [updateDocument] = useUpdateDocumentMutation();
  const [updateExploration] = useUpdateExplorationMutation();

  return useCallback(
    (item: PinnableItem, pinned: boolean | number) => {
      const collection_position = toCollectionPosition(pinned);
      return match(item)
        .with(
          { model: "card" },
          { model: "dataset" },
          { model: "metric" },
          { model: "product-analysis" },
          ({ id }) => updateCard({ id, collection_position }),
        )
        .with({ model: "dashboard" }, ({ id }) =>
          updateDashboard({ id, collection_position }),
        )
        .with({ model: "document" }, ({ id }) =>
          updateDocument({ id, collection_position }),
        )
        .with({ model: "exploration" }, ({ id }) =>
          updateExploration({ id, collection_position }),
        )
        .exhaustive();
    },
    [updateCard, updateDashboard, updateDocument, updateExploration],
  );
}
