import { useMemo } from "react";

import {
  useListActionProvidersQuery,
  useListHttpActionsQuery,
} from "metabase-enterprise/api";

import { useHttpActionUsages } from "../../hooks/use-http-action-usages";

import { getRows } from "./utils";

type UseHttpActionRowsOpts = {
  archived: boolean;
};

/** The table rows of the HTTP actions, archived or not, with the data apps that list each one. */
export function useHttpActionRows({ archived }: UseHttpActionRowsOpts) {
  const actionsQuery = useListHttpActionsQuery({ archived });
  const providersQuery = useListActionProvidersQuery();
  const usagesQuery = useHttpActionUsages();

  const rows = useMemo(
    () =>
      getRows(
        actionsQuery.data ?? [],
        providersQuery.data ?? [],
        usagesQuery.usages,
      ),
    [actionsQuery.data, providersQuery.data, usagesQuery.usages],
  );

  return {
    rows,
    isLoading:
      actionsQuery.isLoading ||
      providersQuery.isLoading ||
      usagesQuery.isLoading,
    error: actionsQuery.error ?? providersQuery.error ?? usagesQuery.error,
  };
}
