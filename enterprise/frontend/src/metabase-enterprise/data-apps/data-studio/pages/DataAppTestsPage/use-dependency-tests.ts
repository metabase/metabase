import { useMemo } from "react";

import { skipToken, useListCollectionItemsQuery } from "metabase/api";
import {
  useListActionTestsQuery,
  useListCardTestsQuery,
} from "metabase-enterprise/api";
import type { DataApp } from "metabase-types/api";

import { getDependencies, getDependencyTests } from "./utils";

export function useDependencyTests(app: DataApp) {
  const items = useListCollectionItemsQuery({
    id: app.resource_collection_id,
    models: ["card", "dataset", "metric", "action"],
    "show-dashboard-questions": true,
  });
  const collectionItems = items.isError ? undefined : items.currentData?.data;
  const dependencies = useMemo(
    () => getDependencies(collectionItems ?? []),
    [collectionItems],
  );
  const cards = useListCardTestsQuery(
    dependencies.some((node) => node.type === "card") ? {} : skipToken,
  );
  const actions = useListActionTestsQuery(
    dependencies.some((node) => node.type === "action") ? {} : skipToken,
  );
  const queries = [items, cards, actions];
  return {
    rows: getDependencyTests(dependencies, {
      card: cards.currentData,
      action: actions.currentData,
    }),
    isLoading: queries.some((query) => query.isFetching && !query.currentData),
    error: items.error ?? cards.error ?? actions.error,
  };
}
