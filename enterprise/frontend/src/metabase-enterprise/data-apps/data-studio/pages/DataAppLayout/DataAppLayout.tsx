import { usePageTitle } from "metabase/hooks/use-page-title";
import { Outlet } from "metabase/router";

import { useRouteDataApp } from "../../hooks/use-route-data-app";

export function DataAppLayout() {
  const { app } = useRouteDataApp();

  usePageTitle(app?.name ?? "", { titleIndex: 1 });

  return <Outlet />;
}
