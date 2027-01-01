import { Route } from "metabase/router";

import { QUALITY_CHECKS_ROUTE_PATH } from "./urls";

const qualityCheckListPage = () =>
  import(
    /* webpackChunkName: "data-studio-quality-checks" */ "./pages/QualityCheckListPage"
  ).then(({ QualityCheckListPage }) => ({ Component: QualityCheckListPage }));

export function getDataStudioQualityCheckRoutes() {
  return (
    <Route path={QUALITY_CHECKS_ROUTE_PATH}>
      <Route index lazy={qualityCheckListPage} />
      <Route path=":checkId" lazy={qualityCheckListPage} />
    </Route>
  );
}
