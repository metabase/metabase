import { Route } from "metabase/router";
import * as Urls from "metabase/urls";

const worktreeListPage = () =>
  import(
    /* webpackChunkName: "data-studio-worktrees" */ "./pages/WorktreeListPage"
  ).then(({ WorktreeListPage }) => ({ Component: WorktreeListPage }));

const pushChangesPage = () =>
  import(/* webpackChunkName: "push-changes" */ "./pages/PushChangesPage").then(
    ({ PushChangesPage }) => ({ Component: PushChangesPage }),
  );

export function getRoutes() {
  return <Route path={Urls.pushChanges()} lazy={pushChangesPage} />;
}

export function getDataStudioRoutes() {
  return <Route path="worktrees" lazy={worktreeListPage} />;
}
