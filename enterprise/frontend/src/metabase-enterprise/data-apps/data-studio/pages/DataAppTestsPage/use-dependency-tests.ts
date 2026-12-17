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

export function useDependencyTests(app: DataApp) {
  const items = useListCollectionItemsQuery({
    id: app.resource_collection_id,
    models: ["card", "dataset", "metric", "action"],
    "show-dashboard-questions": true,
  });
  const graph = useGetDependencyGraphQuery(
    PLUGIN_DEPENDENCIES.isEnabled
      ? { type: "data-app", id: app.id }
      : skipToken,
  );
  const collectionItems = items.isError ? undefined : items.currentData?.data;
  const graphData = graph.isError ? undefined : graph.currentData;
  const dependencies = useMemo(
    () => getDependencies(app, collectionItems ?? [], graphData),
    [app, collectionItems, graphData],
  );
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
    card: cards.isError ? undefined : cards.currentData,
    action: actions.isError ? undefined : actions.currentData,
    transform: transforms.isError ? undefined : transforms.currentData,
    segment: segments.isError ? undefined : segments.currentData,
    measure: measures.isError ? undefined : measures.currentData,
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
    isLoading: queries.some((query) => query.isFetching && !query.currentData),
    isFetching: queries.some((query) => query.isFetching),
    itemsError: items.isError,
    graphError: graph.isError,
    catalogError: Object.values(catalogs).some((query) => query.isError),
    refreshCatalog: (type: DataTestType) => catalogs[type].refetch(),
  };
}
