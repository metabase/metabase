import {
  type DefinedQuery,
  type MetabaseQueryDefinition,
  defineQuery,
} from "@metabase/embedding-sdk-react/data-app";

import type { TestStageWithSourceSpec } from "metabase-types/api";

export type DefinedOlderAppQuery = MetabaseQueryDefinition & DefinedQuery;

export const defineOlderAppQuery = (
  query: TestStageWithSourceSpec,
): DefinedOlderAppQuery =>
  // An app compiled against an older package passes `defineQuery` a table or
  // card query, which the types no longer admit and the runtime still runs.
  defineQuery(query as unknown as MetabaseQueryDefinition);
