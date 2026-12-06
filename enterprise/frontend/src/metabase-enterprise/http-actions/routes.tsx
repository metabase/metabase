import type { ComponentType } from "react";

import { loadCodeEditor } from "metabase/common/components/CodeEditor";
import { Route } from "metabase/router";

const loadPages = () =>
  import(/* webpackChunkName: "http-actions" */ "./pages");

const page = (name: keyof Awaited<ReturnType<typeof loadPages>>) => () =>
  loadPages().then((pages) => ({ Component: pages[name] }));

// the editor of a JSON or text body is ready when the page appears
const httpActionPage = () =>
  Promise.all([loadPages(), loadCodeEditor()]).then(([{ HttpActionPage }]) => ({
    Component: HttpActionPage,
  }));

export function getDataStudioHttpActionRoutes(IsAdmin: ComponentType) {
  return (
    <Route path="http-actions" element={<IsAdmin />}>
      <Route index lazy={page("HttpActionListPage")} />
      <Route path="archived" lazy={page("ArchivedHttpActionListPage")} />
      {/* one route per page, with the tab as an optional segment, so moving between tabs keeps the draft */}
      <Route path="new/:tab?" lazy={httpActionPage} />
      <Route
        path="new/template/:providerId/:templateId/:tab?"
        lazy={httpActionPage}
      />
      <Route path="secrets" lazy={page("HttpRequestSecretListPage")} />
      <Route path="variables" lazy={page("HttpRequestEnvListPage")} />
      <Route path=":actionId/:tab?" lazy={httpActionPage} />
    </Route>
  );
}
