import { useMemo } from "react";
import { useInterval } from "react-use";

import { skipToken, useListCollectionItemsQuery } from "metabase/api";
import { PLUGIN_DEPENDENCIES } from "metabase/plugins";
import { POLLING_INTERVAL } from "metabase/transforms/constants";
import {
  useGetDependencyGraphQuery,
  useListActionTestsQuery,
  useListCardTestsQuery,
  useListMeasureTestsQuery,
  useListSegmentTestsQuery,
  useListTransformTestsQuery,
} from "metabase-enterprise/api";
import type { DataApp, DataTestType } from "metabase-types/api";

import { getDependencies, getDependencyTests } from "./utils";

export function useAppTestDependencies(
  app: DataApp,
  options?: { refetchOnMountOrArgChange: boolean },
) {
  const items = useListCollectionItemsQuery(
    {
      id: app.resource_collection_id,
      models: ["card", "dataset", "metric", "action"],
      "show-dashboard-questions": true,
    },
    options,
  );
  const graph = useGetDependencyGraphQuery(
    PLUGIN_DEPENDENCIES.isEnabled
      ? { type: "data-app", id: app.id }
      : skipToken,
    options,
  );
  const collectionItems =
    items.error != null ? undefined : items.currentData?.data;
  const graphData = graph.error != null ? undefined : graph.currentData;
  const dependencies = useMemo(
    () => getDependencies(app, collectionItems ?? [], graphData),
    [app, collectionItems, graphData],
  );
  return { items, graph, dependencies };
}

export function useDependencyTests(app: DataApp) {
  const { items, graph, dependencies } = useAppTestDependencies(app);
  const hasSubject = (type: DataTestType) =>
    dependencies.some((node) => node.type === type);
  // The graph also includes archived upstream entities.
  const request = (type: DataTestType) =>
    hasSubject(type) ? { "include-archived": true } : skipToken;
  const cards = useListCardTestsQuery(request("card"));
  const actions = useListActionTestsQuery(request("action"));
  const transforms = useListTransformTestsQuery(
    hasSubject("transform") ? {} : skipToken,
  );
  const segments = useListSegmentTestsQuery(request("segment"));
  const measures = useListMeasureTestsQuery(request("measure"));
  const catalogs = {
    card: cards,
    action: actions,
    transform: transforms,
    segment: segments,
    measure: measures,
  };
  const queries = [items, graph, ...Object.values(catalogs)];
  const rows = getDependencyTests(dependencies, {
    card: cards.error != null ? undefined : cards.currentData,
    action: actions.error != null ? undefined : actions.currentData,
    transform: transforms.error != null ? undefined : transforms.currentData,
    segment: segments.error != null ? undefined : segments.currentData,
    measure: measures.error != null ? undefined : measures.currentData,
  });
  const runningTypes = new Set(
    rows.flatMap((row) =>
      row.tests
        .filter((test) => test.run?.status === "started")
        .map((test) => test.type),
    ),
  );
  useInterval(
    () => {
      for (const type of runningTypes) {
        catalogs[type].refetch();
      }
    },
    runningTypes.size ? POLLING_INTERVAL : null,
  );

  return {
    rows,
    // RTK Query keeps the previous error during a retry. Keep the partial
    // tree mounted so a retry doesn't reset the selected scope or filters.
    isLoading: queries.some(
      (query) => query.isFetching && !query.currentData && query.error == null,
    ),
    isFetching: queries.some((query) => query.isFetching),
    itemsError: items.error != null,
    graphError: graph.error != null,
    catalogError: Object.values(catalogs).some((query) => query.error != null),
    refreshCatalog: (type: DataTestType) => catalogs[type].refetch(),
    retry: () =>
      queries
        .filter((query) => query.isError)
        .forEach((query) => query.refetch()),
  };
}
