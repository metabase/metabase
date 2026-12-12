import { type ComponentType, Suspense, lazy } from "react";
import { t } from "ttag";

import { loadCodeEditor } from "metabase/common/components/CodeEditor";
import { DelayedLoadingSpinner } from "metabase/common/components/DelayedLoading";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { Outlet, Route } from "metabase/router";
import type { DataApp, HttpAction } from "metabase-types/api";

const loadPages = () =>
  import(/* webpackChunkName: "http-actions" */ "./pages");

type PageName =
  | "HttpServiceListPage"
  | "HttpServicePage"
  | "HttpRequestSecretPage"
  | "NewHttpRequestSecretPage"
  | "HttpRequestEnvPage"
  | "NewHttpRequestEnvPage"
  | "HttpRequestIdentityPage";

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
  app: DataApp;
  action: HttpAction;
  tab: string | undefined;
};

/** The page of an app's HTTP action, in the HTTP actions chunk. */
export function LazyHttpActionPage(props: LazyHttpActionPageProps) {
  return (
    <Suspense fallback={<DelayedLoadingSpinner />}>
      <HttpActionPage {...props} />
    </Suspense>
  );
}

/** The routes under Data actions of the Identity tab; each needs an admin. */
export function getDataActionRoutes(IsAdmin: ComponentType) {
  return (
    <Route element={<IsAdmin />}>
      <Route path="identity" lazy={page("HttpRequestIdentityPage")} />
    </Route>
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
          lazy={page("NewHttpRequestEnvPage")}
        />
        <Route
          path=":serviceId/variables/:id/:tab?"
          lazy={page("HttpRequestEnvPage")}
        />
      </Route>
    </Route>
  );
}
