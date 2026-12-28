import { Route } from "metabase/router";

const worktreeListPage = () =>
  import(
    /* webpackChunkName: "data-studio-worktrees" */ "./pages/WorktreeListPage"
  ).then(({ WorktreeListPage }) => ({ Component: WorktreeListPage }));

const tableRemappingListPage = () =>
  import(
    /* webpackChunkName: "table-remapping" */ "./pages/TableRemappingListPage"
  ).then(({ TableRemappingListPage }) => ({
    Component: TableRemappingListPage,
  }));

export function getDataStudioRoutes() {
  return <Route path="worktrees" lazy={worktreeListPage} />;
}

export function getTransformRoutes() {
  return <Route path="table-remapping" lazy={tableRemappingListPage} />;
}
