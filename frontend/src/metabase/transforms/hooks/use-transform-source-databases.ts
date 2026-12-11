import { useMemo } from "react";

import { useListDatabasesQuery } from "metabase/api/database";

export const useTransformSourceDatabases = () => {
  const { data, isLoading, error } = useListDatabasesQuery({
    include_analytics: true,
  });

  const databases = useMemo(
    () =>
      data?.data.filter(
        (database) => database.transforms_permissions === "write",
      ),
    [data],
  );

  return { databases, isLoading, error };
};
