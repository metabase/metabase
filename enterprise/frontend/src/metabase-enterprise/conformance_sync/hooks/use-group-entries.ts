import { useEffect, useMemo } from "react";
import { shallowEqual } from "react-redux";

import type { ConformanceGroupEntriesByDatabase } from "metabase/plugins";
import { useDispatch, useSelector } from "metabase/redux";
import type { State } from "metabase/redux/store";
import { conformanceSyncApi } from "metabase-enterprise/api";
import type { DatabaseId } from "metabase-types/api";

import { getGroupEntries } from "../utils";

type EnterpriseApiState = Parameters<
  ReturnType<
    typeof conformanceSyncApi.endpoints.listDatabaseConformanceGroups.select
  >
>[0];

/**
 * Loads the Conformance Groups of each database in `databaseIds` and returns their tree entries. A database is
 * missing from the map until its groups have loaded, and when the request fails. The entries follow the API cache, so
 * they change when a request refetches the groups (e.g. after a close rule is saved).
 */
export function useGroupEntries(
  databaseIds: readonly DatabaseId[],
): ConformanceGroupEntriesByDatabase {
  const dispatch = useDispatch();

  // a new array with the same ids must not load or compute again
  const databaseIdsKey = databaseIds.join(",");
  const stableDatabaseIds = useMemo(
    () => (databaseIdsKey === "" ? [] : databaseIdsKey.split(",").map(Number)),
    [databaseIdsKey],
  );

  // The trees load any number of databases, so one query hook per database is not possible. The subscriptions keep
  // the responses in the API cache while the tree is open.
  useEffect(() => {
    const subscriptions = stableDatabaseIds.map((databaseId) =>
      dispatch(
        conformanceSyncApi.endpoints.listDatabaseConformanceGroups.initiate(
          databaseId,
        ),
      ),
    );

    return () => {
      subscriptions.forEach((subscription) => subscription.unsubscribe());
    };
  }, [dispatch, stableDatabaseIds]);

  const groupSelectors = useMemo(
    () =>
      stableDatabaseIds.map((databaseId) =>
        conformanceSyncApi.endpoints.listDatabaseConformanceGroups.select(
          databaseId,
        ),
      ),
    [stableDatabaseIds],
  );

  const responses = useSelector(
    (state: State) =>
      groupSelectors.map(
        (selectGroups) =>
          // The enterprise endpoints live in the same "metabase-api" slice as the OSS ones; `State` only types that
          // slice with the OSS tag types.
          selectGroups(state as EnterpriseApiState).data,
      ),
    shallowEqual,
  );

  return useMemo(
    () =>
      new Map(
        stableDatabaseIds.flatMap((databaseId, index) => {
          const response = responses[index];
          return response != null
            ? [[databaseId, getGroupEntries(response)] as const]
            : [];
        }),
      ),
    [stableDatabaseIds, responses],
  );
}
