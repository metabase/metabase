import * as Yup from "yup";

import {
  COLLECTION_ITEM_MODELS,
  type CardDisplayType,
  type CollectionItemModel,
  cardDisplayTypes,
} from "metabase-types/api";

/**
 * A collection's header as its skeleton draws it. The text is filler of the
 * same length, never the collection's own.
 */
export const COLLECTION_HEADER_SKETCH_SCHEMA = Yup.object({
  name: Yup.string().defined(),
  description: Yup.string(),
  /** An editable collection keeps room for a description it doesn't have. */
  isEditable: Yup.boolean().defined(),
  canWrite: Yup.boolean().defined(),
});

const COLLECTION_ITEM_SKETCH_SCHEMA = Yup.object({
  model: Yup.mixed<CollectionItemModel>()
    .oneOf([...COLLECTION_ITEM_MODELS])
    .defined(),
  display: Yup.mixed<CardDisplayType>().oneOf([...cardDisplayTypes]),
  name: Yup.string().defined(),
  /** The name shown for whoever last edited the item. */
  editorName: Yup.string(),
  /** Filler for the start of the item's description, which pinned cards show. */
  description: Yup.string(),
});

/**
 * A page of a collection's items as its skeleton draws them. The text is
 * filler of the same length, never the items' own.
 */
export const COLLECTION_ITEM_SKETCHES_SCHEMA = Yup.array(
  COLLECTION_ITEM_SKETCH_SCHEMA,
).defined();
