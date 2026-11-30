import { useMemo } from "react";

import type {
  ConformanceGroupEntriesByDatabase,
  ConformanceTreeDatabase,
} from "metabase/plugins";
import type { State } from "metabase/redux/store";
import { conformanceSyncApi } from "metabase-enterprise/api";
import type { DatabaseId } from "metabase-types/api";

import { getGroupEntries } from "../utils";

import { useCachedQueries } from "./use-cached-queries";

const { listDatabaseConformanceGroups } = conformanceSyncApi.endpoints;

type EnterpriseApiState = Parameters<
  ReturnType<typeof listDatabaseConformanceGroups.select>
>[0];

const initiateGroups = (databaseId: DatabaseId) =>
  listDatabaseConformanceGroups.initiate(databaseId);

const makeGroupsSelector = (databaseId: DatabaseId) => {
  const selectGroups = listDatabaseConformanceGroups.select(databaseId);
  // The enterprise endpoints live in the same "metabase-api" slice as the OSS ones; `State` only types that slice with
  // the OSS tag types.
  return (state: State) => selectGroups(state as EnterpriseApiState).data;
};

/**
 * Loads the Conformance Groups of each loaded database in `databases` and returns their tree entries. A database is
 * missing from the map until its groups have loaded, and when the request fails. The entries follow the API cache, so
 * they change when a request refetches the groups (e.g. after a close rule is saved).
 */
export function useGroupEntries(
  databases: readonly ConformanceTreeDatabase[],
): ConformanceGroupEntriesByDatabase {
  const { ids, data: responses } = useCachedQueries(
    databases.flatMap((database) =>
      database.loaded === true ? [database.value.databaseId] : [],
    ),
    initiateGroups,
    makeGroupsSelector,
  );

  return useMemo(
    () =>
      new Map(
        ids.flatMap((databaseId, index) => {
          const response = responses[index];
          return response != null
            ? [[databaseId, getGroupEntries(response)] as const]
            : [];
        }),
      ),
    [ids, responses],
  );
}
