import { useListDatabasesQuery } from "metabase/api";
import { getUser } from "metabase/current-user";
import { getDashboard } from "metabase/dashboard/shell-selectors";
import { AdminNavbar } from "metabase/nav/components/AdminNavbar";
import { MainNavbar } from "metabase/nav/components/MainNavbar";
import { useSelector } from "metabase/redux";
import { useLocation } from "metabase/router";
import { getAdminPaths } from "metabase/selectors/admin";

export function Navbar() {
  const { pathname } = useLocation();
  const user = useSelector(getUser);
  const adminPaths = useSelector(getAdminPaths);
  // Can't use the dashboard entity loader instead.
  // The dashboard page uses DashboardsApi.get directly,
  // so we can't re-use data between these components.
  const dashboard = useSelector(getDashboard);
  const isAdminApp = pathname.startsWith("/admin/");
  useListDatabasesQuery();

  if (!user) {
    return null;
  }

  return isAdminApp ? (
    <AdminNavbar path={pathname} adminPaths={adminPaths} />
  ) : (
    <MainNavbar dashboard={dashboard} />
  );
}
