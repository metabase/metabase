import { useEffect, useState } from "react";

import { useDispatch } from "metabase/redux";
import { remoteSyncApi } from "metabase-enterprise/api/remote-sync";
import type {
  CardType,
  RemoteSyncChangeDiff,
  RemoteSyncDirtyItem,
  RemoteSyncDirtyItemKey,
  RemoteSyncItemModel,
} from "metabase-types/api";

/** What a change is to the user: like its model, but telling questions, models and metrics apart. */
export type ChangeType = Exclude<RemoteSyncItemModel, "card"> | CardType;

export type CardTypes = ReadonlyMap<RemoteSyncDirtyItemKey, CardType>;

const DEFAULT_CARD_TYPE: CardType = "question";

export function getChangeType(
  change: Pick<RemoteSyncDirtyItem, "key" | "model">,
  cardTypes: CardTypes,
): ChangeType {
  return change.model === "card"
    ? (cardTypes.get(change.key) ?? DEFAULT_CARD_TYPE)
    : change.model;
}

export function getCardTypeFromDiff(
  diff: Pick<RemoteSyncChangeDiff, "before" | "after"> | undefined,
): CardType {
  // Only a top-level key starts a line, so a nested `type` can't match
  const match = /^type: (question|model|metric)$/m.exec(
    diff?.after ?? diff?.before ?? "",
  );
  switch (match?.[1]) {
    case "model":
    case "metric":
      return match[1];
    default:
      return DEFAULT_CARD_TYPE;
  }
}

/**
 * Whether each changed card is a question, a model or a metric. A card is missing until its type has loaded.
 *
 * PROTOTYPE: the list of changes doesn't have the type of a card, so this reads it from the YAML of every changed card,
 * one request each. In production the list should have it.
 */
export function useCardTypes(changes: RemoteSyncDirtyItem[]): CardTypes {
  const dispatch = useDispatch();
  const [cardTypes, setCardTypes] = useState<CardTypes>(new Map());

  useEffect(() => {
    const keys = changes
      .filter(({ key, model }) => model === "card" && !cardTypes.has(key))
      .map(({ key }) => key);
    if (keys.length === 0) {
      return;
    }

    let isCancelled = false;
    const loadCardTypes = async () => {
      const loaded = await Promise.all(
        keys.map(async (key) => {
          const { data } = await dispatch(
            remoteSyncApi.endpoints.getRemoteSyncChangeDiff.initiate(
              { key },
              { subscribe: false },
            ),
          );
          return [key, getCardTypeFromDiff(data)] as const;
        }),
      );
      if (!isCancelled) {
        setCardTypes((prev) => new Map([...prev, ...loaded]));
      }
    };
    loadCardTypes();

    return () => {
      isCancelled = true;
    };
  }, [changes, cardTypes, dispatch]);

  return cardTypes;
}
