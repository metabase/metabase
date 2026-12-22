/* eslint-disable @typescript-eslint/no-unsafe-call, @typescript-eslint/no-unsafe-return -- FIXME: any-typed values */
import * as ML from "cljs/metabase.lib.js";
import { type JsMetadata, metadataProvider } from "metabase-lib";
import type {
  CardId,
  CardType,
  DatasetQuery,
  FieldId,
  OpaqueDatasetQuery,
  TableId,
  TestNativeQuerySpec,
  TestQuerySpec,
  TestStageSpec,
} from "metabase-types/api";

import type {
  CardMetadata,
  Clause,
  ClauseType,
  ColumnMetadata,
  Join,
  MeasureMetadata,
  MetadataProvider,
  MetricMetadata,
  Query,
  SegmentMetadata,
  TableMetadata,
} from "./types";

/**
 * Use this in combination with Lib.metadataProvider(databaseId, legacyMetadata) and
 Lib.tableOrCardMetadata(metadataProvider, tableOrCardId);
 */
export function queryFromTableOrCardMetadata(
  queryOrMetadataProvider: Query | MetadataProvider,
  tableOrCardMetadata: TableMetadata | CardMetadata,
): Query {
  return ML.query(queryOrMetadataProvider, tableOrCardMetadata);
}

export function xrayCellQuery(query: Query): unknown {
  return ML.xray_cell_query(query);
}

export function suggestedName(query: Query): string {
  return ML.suggestedName(query);
}

export function stageCount(query: Query): number {
  return ML.stage_count(query);
}

/**
 * Whether Lib's notebook rule allows a step at a stage. A negative `stageIndex` counts from the last stage, and
 * empty earlier stages are skipped. Database features and `hasData` are checked by the caller.
 */
export function notebookAllowsStep(
  query: Query,
  stageIndex: number,
  clauseType: ClauseType,
): boolean {
  const allowed: unknown = ML.notebook_allows_step(
    query,
    stageIndex,
    clauseType,
  );
  return allowed === true;
}

export function stageIndexes(query: Query): number[] {
  return Array.from(
    { length: stageCount(query) },
    (_, stageIndex) => stageIndex,
  );
}

export const hasClauses = (query: Query, stageIndex: number): boolean => {
  return ML.has_clauses(query, stageIndex);
};

export function appendStage(query: Query): Query {
  return ML.append_stage(query);
}

export function dropStage(query: Query): Query {
  return ML.drop_stage(query);
}

export function dropEmptyStages(query: Query): Query {
  return ML.drop_empty_stages(query);
}

export function ensureFilterStage(query: Query): Query {
  return ML.ensure_filter_stage(query);
}

export function removeClause(
  query: Query,
  stageIndex: number,
  targetClause: Clause | Join,
): Query {
  return ML.remove_clause(query, stageIndex, targetClause);
}

export function replaceClause(
  query: Query,
  stageIndex: number,
  targetClause: Clause | Join,
  newClause:
    | Clause
    | ColumnMetadata
    | MeasureMetadata
    | MetricMetadata
    | SegmentMetadata
    | Join,
): Query {
  return ML.replace_clause(query, stageIndex, targetClause, newClause);
}

/**
 * Whether both are the same clause of a query. It compares identity, not content: two `Count()`
 * aggregations in one query are different clauses.
 *
 * Use it to find a clause again in a later version of the same query in memory. Replacing a clause,
 * for example to rename or edit it, makes a different clause, and replacing a clause that it refers
 * to can too. The answer does not hold across a reload of the query.
 */
export function isSameClause(clause: Clause, otherClause: Clause): boolean {
  return ML.same_clause_QMARK_(clause, otherClause);
}

export function swapClauses(
  query: Query,
  stageIndex: number,
  sourceClause: Clause,
  targetClause: Clause,
): Query {
  return ML.swap_clauses(query, stageIndex, sourceClause, targetClause);
}

export function primarySourceTableId(query: Query): TableId | null {
  return ML.primary_source_table_id(query);
}

export function primarySourceCardId(query: Query): CardId | null {
  return ML.primary_source_card_id(query);
}

export function allSourceTableIds(query: Query): TableId[] {
  return ML.all_source_table_ids(query);
}

export function allSourceCardIds(query: Query): CardId[] {
  return ML.all_source_card_ids(query);
}

export function allFieldIds(query: Query): FieldId[] {
  return ML.all_field_ids(query);
}

export function canRun(query: Query, cardType: CardType): boolean {
  return ML.can_run(query, cardType);
}

export function canSave(query: Query, cardType: CardType): boolean {
  return ML.can_save(query, cardType);
}

export function asReturned(
  query: Query,
  stageIndex: number,
  cardId: CardId | undefined,
): { query: Query; stageIndex: number } {
  return ML.as_returned(query, stageIndex, cardId);
}

export function previewQuery(
  query: Query,
  stageIndex: number,
  clauseType: ClauseType,
  clauseIndex: number | null,
): Query | null {
  return ML.preview_query(query, stageIndex, clauseType, clauseIndex);
}

export function fromJsQuery(
  metadataProvider: MetadataProvider,
  jsQuery: OpaqueDatasetQuery | DatasetQuery,
): Query {
  return ML.from_js_query(metadataProvider, jsQuery);
}

export function fromJsQueryAndMetadata(
  metadata: JsMetadata,
  jsQuery: OpaqueDatasetQuery | DatasetQuery,
): Query {
  return fromJsQuery(metadataProvider(jsQuery.database, metadata), jsQuery);
}

export function toJsQuery(query: Query): OpaqueDatasetQuery {
  return ML.to_js_query(query);
}

/**
 * A copy of RTK Query args with every Lib clause UUID replaced by its position,
 * for use as an endpoint's `serializeQueryArgs`. The same args object returns
 * the same copy.
 */
export function canonicalizeLibUuids(
  queryArgs: object,
): Record<string, unknown> {
  return ML.canonicalize_lib_uuids(queryArgs);
}

export function createTestQuery(
  metadataProvider: MetadataProvider,
  querySpec: TestQuerySpec,
): Query {
  return ML.test_query(metadataProvider, querySpec);
}

export function appendTestStage(query: Query, stageSpec: TestStageSpec): Query {
  return ML.append_test_stage(query, stageSpec);
}

export function createTestNativeQuery(
  metadataProvider: MetadataProvider,
  nativeQuerySpec: TestNativeQuerySpec,
): Query {
  return ML.test_native_query(metadataProvider, nativeQuerySpec);
}

export function createTestJsQuery(
  metadataProvider: MetadataProvider,
  querySpec: TestQuerySpec,
): OpaqueDatasetQuery {
  return toJsQuery(createTestQuery(metadataProvider, querySpec));
}

export function createTestJsNativeQuery(
  metadataProvider: MetadataProvider,
  nativeQuerySpec: TestNativeQuerySpec,
): OpaqueDatasetQuery {
  return toJsQuery(createTestNativeQuery(metadataProvider, nativeQuerySpec));
}
