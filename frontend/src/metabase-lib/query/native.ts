/* eslint-disable @typescript-eslint/no-unsafe-call, @typescript-eslint/no-unsafe-return -- FIXME: any-typed values */
import * as ML from "cljs/metabase.lib.js";
import type { DatabaseId, TemplateTag } from "metabase-types/api";

import type {
  MetadataProvider,
  Query,
  TableMetadata,
  ValidationError,
} from "./types";

export const variableTemplateTags = new Set([
  "boolean",
  "date",
  "dimension",
  "number",
  "table",
  "temporal-unit",
  "text",
]);

export function isVariableTemplateTag(type: string | TemplateTag): boolean {
  if (typeof type === "string") {
    return variableTemplateTags.has(type);
  }
  return variableTemplateTags.has(type.type);
}

export function nativeQuery(
  databaseId: DatabaseId,
  metadata: MetadataProvider,
  innerQuery: string,
): Query {
  return ML.native_query(databaseId, metadata, innerQuery);
}

/**
 * Whether the query is a single native stage and nothing else. Unlike
 * `queryDisplayInfo(query).isNative`, this is false when MBQL stages follow a
 * native first stage.
 */
export function isNativeOnlyQuery(query: Query): boolean {
  return ML.native_only_query_QMARK_(query);
}

/**
 * Whether any stage of the query is native, including the stages inside joins.
 * Unlike `queryDisplayInfo(query).isNative`, it doesn't stop at the first stage.
 * SQL of the saved questions that the query is based on doesn't count.
 */
export function hasNativeStage(query: Query): boolean {
  return ML.has_native_stage_QMARK_(query);
}

export function rawNativeQuery(query: Query): string {
  return ML.raw_native_query(query);
}

export function withNativeQuery(query: Query, innerQuery: string): Query {
  return ML.with_native_query(query, innerQuery);
}

export function withTemplateTags(query: Query, tags: TemplateTag[]): Query {
  return ML.with_template_tags(query, tags);
}

export function templateTags(query: Query): TemplateTag[] {
  return ML.template_tags(query);
}

export function hasWritePermission(query: Query): boolean {
  return ML.has_write_permission(query);
}

export function withDifferentDatabase(
  query: Query,
  databaseId: DatabaseId,
  metadata: MetadataProvider,
): Query {
  return ML.with_different_database(query, databaseId, metadata);
}

export function engine(query: Query): string | null {
  return ML.engine(query);
}

type NativeExtras = {
  collection?: string | null;
};

/**
 * Returns the extra keys for native queries associated with this query.
 */
export function nativeExtras(query: Query): NativeExtras | null {
  return ML.native_extras(query);
}

export function nativeCollectionTable(query: Query): TableMetadata | null {
  return ML.native_collection_table(query);
}

/**
 * Updates the extras required for the db to run this query. The first stage must be a native type. Will ignore extras
 * not in `required-native-extras`.
 */
export function withNativeExtras(
  query: Query,
  nativeExtras: NativeExtras | null,
): Query {
  return ML.with_native_extras(query, nativeExtras);
}

/**
 * Validates if the template tags in query are all valid and well-formed.
 */
export function validateTemplateTags(query: Query): ValidationError[] {
  return ML.validate_template_tags(query);
}
