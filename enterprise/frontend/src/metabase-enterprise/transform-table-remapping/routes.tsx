import { Route } from "metabase/router";

const transformTableRemappingListPage = () =>
  import(
    /* webpackChunkName: "transform-table-remapping" */ "./pages/TransformTableRemappingListPage"
  ).then(({ TransformTableRemappingListPage }) => ({
    Component: TransformTableRemappingListPage,
  }));

export function getTransformRoutes() {
  return (
    <Route path="table-remapping" lazy={transformTableRemappingListPage} />
  );
}
