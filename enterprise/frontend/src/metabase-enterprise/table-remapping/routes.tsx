import { Route } from "metabase/router";

const tableRemappingListPage = () =>
  import(
    /* webpackChunkName: "table-remapping" */ "./pages/TableRemappingListPage"
  ).then(({ TableRemappingListPage }) => ({
    Component: TableRemappingListPage,
  }));

export function getTransformRoutes() {
  return <Route path="table-remapping" lazy={tableRemappingListPage} />;
}
