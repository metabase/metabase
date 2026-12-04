import { useListDatabasesQuery } from "metabase/api";
import { getUser } from "metabase/current-user";
import { AdminNavbar } from "metabase/nav/components/AdminNavbar";
import { MainNavbar } from "metabase/nav/components/MainNavbar";
import { useSelector } from "metabase/redux";
import { useLocation } from "metabase/router";
import { getAdminPaths } from "metabase/selectors/admin";

export function Navbar() {
  const { pathname } = useLocation();
  const user = useSelector(getUser);
  const adminPaths = useSelector(getAdminPaths);
  const isAdminApp = pathname.startsWith("/admin/");
  useListDatabasesQuery();

  if (!user) {
    return null;
  }

  return isAdminApp ? (
    <AdminNavbar path={pathname} adminPaths={adminPaths} />
  ) : (
    <MainNavbar />
  );
}
