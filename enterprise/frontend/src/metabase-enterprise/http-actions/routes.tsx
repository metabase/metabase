import { type ComponentType, Suspense, lazy } from "react";
import { t } from "ttag";

import { loadCodeEditor } from "metabase/common/components/CodeEditor";
import { DelayedLoadingSpinner } from "metabase/common/components/DelayedLoading";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { Outlet, Route } from "metabase/router";
import type { HttpAction } from "metabase-types/api";

import type * as Pages from "./pages";

const loadPages = () =>
  import(/* webpackChunkName: "http-actions" */ "./pages");

type PageName = Exclude<keyof typeof Pages, "HttpActionPage">;

const page = (name: PageName) => () =>
  loadPages().then((pages) => ({ Component: pages[name] }));

// the editor of a JSON or text body is ready when the page appears
const loadActionPages = () => Promise.all([loadPages(), loadCodeEditor()]);

const HttpActionPage = lazy(() =>
  loadActionPages().then(([{ HttpActionPage }]) => ({
    default: HttpActionPage,
  })),
);

type LazyHttpActionPageProps = {
  action: HttpAction;
  tab: string | undefined;
};

/** The page of an HTTP action, in the HTTP actions chunk, for the Data actions page of its id. */
export function LazyHttpActionPage(props: LazyHttpActionPageProps) {
  return (
    <Suspense fallback={<DelayedLoadingSpinner />}>
      <HttpActionPage {...props} />
    </Suspense>
  );
}

function ServicesSectionLayout() {
  usePageTitle(t`Services`);

  return <Outlet />;
}

/** The routes under `services`: the list, a service's page and its tabs, and its secrets and variables; each needs an admin. */
export function getServiceRoutes(IsAdmin: ComponentType) {
  return (
    <Route element={<IsAdmin />}>
      <Route element={<ServicesSectionLayout />}>
        <Route index lazy={page("HttpServiceListPage")} />
        <Route path=":serviceId/:tab?" lazy={page("HttpServicePage")} />
        <Route
          path=":serviceId/secrets/new"
          lazy={page("NewHttpRequestSecretPage")}
        />
        <Route
          path=":serviceId/secrets/:id/:tab?"
          lazy={page("HttpRequestSecretPage")}
        />
        <Route
          path=":serviceId/variables/new"
          lazy={page("NewHttpRequestVariablePage")}
        />
        <Route
          path=":serviceId/variables/:id/:tab?"
          lazy={page("HttpRequestVariablePage")}
        />
      </Route>
    </Route>
  );
}
