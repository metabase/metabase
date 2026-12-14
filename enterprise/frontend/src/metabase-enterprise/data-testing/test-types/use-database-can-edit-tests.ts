import { useListDatabasesQuery } from "metabase/api";
import { hasNativeWritePermissions } from "metabase/common/utils/database";
import type { DatabaseId } from "metabase-types/api";

import type { DataTestCanEditResult } from "../types";

export function useDatabaseCanEditTests({
  databaseId,
  canWriteSubject,
  isLoading: isLoadingSubject,
  error: subjectError,
}: {
  databaseId: DatabaseId | undefined;
  canWriteSubject: boolean;
  isLoading: boolean;
  error?: unknown;
}): DataTestCanEditResult {
  const {
    data: databases,
    isLoading: isLoadingDatabases,
    error: databasesError,
  } = useListDatabasesQuery();
  const database = databases?.data.find(({ id }) => id === databaseId);

  return {
    canEdit:
      canWriteSubject &&
      database !== undefined &&
      hasNativeWritePermissions(database),
    isLoading: isLoadingSubject || isLoadingDatabases,
    error: subjectError ?? databasesError,
  };
}
