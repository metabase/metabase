import { useCallback, useMemo } from "react";

import { useListDatabasesQuery } from "metabase/api";
import {
  canUserCreateNativeQueries,
  canUserCreateQueries,
} from "metabase/current-user";
import { getHasDatabaseWithJsonEngine } from "metabase/databases/utils/predicates";
import { canDatabaseRunAnalysisKind } from "metabase/product-analytics-core";
import { useDispatch, useSelector } from "metabase/redux";
import { closeNavbar } from "metabase/redux/app";
import { PRODUCT_ANALYTICS_KINDS } from "metabase-types/api";

import { NewItemMenuView } from "./NewItemMenuView";

type NewItemMenuProps = Omit<
  React.ComponentProps<typeof NewItemMenuView>,
  | "hasDataAccess"
  | "hasNativeWrite"
  | "hasDatabaseWithJsonEngine"
  | "unsupportedAnalysisKinds"
  | "onCloseNavbar"
>;

export const NewItemMenu = (props: NewItemMenuProps) => {
  const { data: databasesResponse } = useListDatabasesQuery();
  const loadedDatabases = databasesResponse?.data;
  const databases = loadedDatabases ?? [];
  // Nothing is unsupported until the databases are known.
  const unsupportedAnalysisKinds = useMemo(
    () =>
      loadedDatabases !== undefined
        ? PRODUCT_ANALYTICS_KINDS.filter(
            (kind) =>
              !loadedDatabases.some((database) =>
                canDatabaseRunAnalysisKind(database, kind),
              ),
          )
        : [],
    [loadedDatabases],
  );
  const hasDataAccess = useSelector(canUserCreateQueries);
  const hasNativeWrite = useSelector(canUserCreateNativeQueries);
  const hasDatabaseWithJsonEngine = getHasDatabaseWithJsonEngine(databases);
  const dispatch = useDispatch();
  const handleCloseNavbar = useCallback(
    () => dispatch(closeNavbar()),
    [dispatch],
  );

  return (
    <NewItemMenuView
      {...props}
      hasDataAccess={hasDataAccess}
      hasNativeWrite={hasNativeWrite}
      hasDatabaseWithJsonEngine={hasDatabaseWithJsonEngine}
      unsupportedAnalysisKinds={unsupportedAnalysisKinds}
      onCloseNavbar={handleCloseNavbar}
    />
  );
};
