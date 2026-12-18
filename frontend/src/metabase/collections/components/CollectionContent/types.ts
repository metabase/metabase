import type * as Yup from "yup";

import type {
  COLLECTION_HEADER_SKETCH_SCHEMA,
  COLLECTION_ITEM_SKETCHES_SCHEMA,
} from "./schemas";

export type CollectionHeaderSketch = Yup.InferType<
  typeof COLLECTION_HEADER_SKETCH_SCHEMA
>;

export type CollectionItemSketch = Yup.InferType<
  typeof COLLECTION_ITEM_SKETCHES_SCHEMA
>[number];
