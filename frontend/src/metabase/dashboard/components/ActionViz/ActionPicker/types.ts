import type { CollectionId, WritebackAction } from "metabase-types/api";

export type CollectionActionMap = Record<CollectionId, WritebackAction[]>;
