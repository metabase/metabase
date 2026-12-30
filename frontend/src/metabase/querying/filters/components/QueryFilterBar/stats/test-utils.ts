import { createMockState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import { selectMetadataProvider } from "metabase/metadata-store";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY } from "metabase-lib/test-helpers";
import { createSampleDatabase } from "metabase-types/api/mocks/presets";

export const createAutoRunQuery = () => {
  const database = createSampleDatabase({ auto_run_queries: true });
  const state = createMockState({
    entities: createMockEntitiesState({ databases: [database] }),
  });
  return Lib.createTestQuery(
    selectMetadataProvider(state, database.id),
    DEFAULT_TEST_QUERY,
  );
};
