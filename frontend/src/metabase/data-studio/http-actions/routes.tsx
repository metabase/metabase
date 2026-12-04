import type { ComponentType } from "react";

import { loadCodeEditor } from "metabase/common/components/CodeEditor";
import { Route } from "metabase/router";

const httpActionListPage = () =>
  import(
    /* webpackChunkName: "http-actions" */ "./pages/HttpActionListPage"
  ).then(({ HttpActionListPage }) => ({ Component: HttpActionListPage }));

const archivedHttpActionListPage = () =>
  import(
    /* webpackChunkName: "http-actions" */ "./pages/ArchivedHttpActionListPage"
  ).then(({ ArchivedHttpActionListPage }) => ({
    Component: ArchivedHttpActionListPage,
  }));

// the editor of a JSON or text body is ready when the page appears
const httpActionPage = () =>
  Promise.all([
    import(/* webpackChunkName: "http-actions" */ "./pages/HttpActionPage"),
    loadCodeEditor(),
  ]).then(([{ HttpActionPage }]) => ({ Component: HttpActionPage }));

const newHttpActionFromTemplatePage = () =>
  import(
    /* webpackChunkName: "http-actions" */ "./pages/NewHttpActionFromTemplatePage"
  ).then(({ NewHttpActionFromTemplatePage }) => ({
    Component: NewHttpActionFromTemplatePage,
  }));

const secretListPage = () =>
  import(/* webpackChunkName: "http-actions" */ "./pages/SecretListPage").then(
    ({ SecretListPage }) => ({ Component: SecretListPage }),
  );

const variableListPage = () =>
  import(
    /* webpackChunkName: "http-actions" */ "./pages/VariableListPage"
  ).then(({ VariableListPage }) => ({ Component: VariableListPage }));

export function getDataStudioHttpActionRoutes(IsAdmin: ComponentType) {
  return (
    <Route path="http-actions" element={<IsAdmin />}>
      <Route index lazy={httpActionListPage} />
      <Route path="archived" lazy={archivedHttpActionListPage} />
      {/* one route per page, with the tab as an optional segment, so moving between tabs keeps the draft */}
      <Route path="new/:tab?" lazy={httpActionPage} />
      <Route path="new/template" lazy={newHttpActionFromTemplatePage} />
      <Route path="secrets" lazy={secretListPage} />
      <Route path="variables" lazy={variableListPage} />
      <Route path=":actionId/:tab?" lazy={httpActionPage} />
    </Route>
  );
}
