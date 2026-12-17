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
  // The specs also save each query as a card, so they write it as a Lib test
  // spec, which `defineQuery` does not type, and name a card by its numeric
  // id. The runtime runs it as the query of an app built for Metabase 65 or 66.
  defineQuery(query as unknown as MetabaseQueryDefinition);
