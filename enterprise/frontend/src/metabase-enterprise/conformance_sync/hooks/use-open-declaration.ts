import { useCallback } from "react";

import { useNavigate } from "metabase/router";
import * as Urls from "metabase/urls";
import { useLazyGetConformanceGroupQuery } from "metabase-enterprise/api";
import type {
  ConformanceDeclaration,
  ConformanceGroupId,
  DatabaseId,
  SchemaName,
  TableId,
} from "metabase-types/api";

/** Data Studio or the admin Table Metadata page. */
export type DataModelPage = "data-studio" | "admin";

type DataModelUrlParams = {
  databaseId: DatabaseId;
  schemaName?: SchemaName;
  tableId?: TableId;
  groupId?: ConformanceGroupId;
};

export function getDataModelUrl(
  page: DataModelPage,
  params: DataModelUrlParams,
): string {
  return page === "data-studio"
    ? Urls.dataStudioData(params)
    : Urls.dataModel(params);
}

/**
 * Opens what sync made from a saved declaration: the sample table of its first group with `?group=`, which selects
 * the group row in the tree and, for shards, expands the schema group row. Without a group (fewer than 2 members
 * with the same columns) it opens the schema of a partitioned table, or the database of shards.
 */
export function useOpenDeclaration(page: DataModelPage) {
  const navigate = useNavigate();
  const [fetchGroup] = useLazyGetConformanceGroupQuery();

  return useCallback(
    async (declaration: ConformanceDeclaration) => {
      const [groupId] = declaration.group_ids;
      if (groupId != null) {
        const { data: group } = await fetchGroup(groupId);
        if (group?.canonical_table_id != null && group.canonical_schema) {
          navigate(
            getDataModelUrl(page, {
              databaseId: declaration.db_id,
              schemaName: group.canonical_schema,
              tableId: group.canonical_table_id,
              groupId,
            }),
          );
          return;
        }
      }

      navigate(
        getDataModelUrl(page, {
          databaseId: declaration.db_id,
          schemaName: declaration.schema ?? undefined,
        }),
      );
    },
    [fetchGroup, navigate, page],
  );
}
