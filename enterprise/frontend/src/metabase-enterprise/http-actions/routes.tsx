import type { ComponentType } from "react";
import { t } from "ttag";

import { usePageTitle } from "metabase/hooks/use-page-title";
import { Outlet, Route } from "metabase/router";

import type * as Pages from "./pages";

const loadPages = () =>
  import(/* webpackChunkName: "http-actions" */ "./pages");

type PageName = keyof typeof Pages;

const page = (name: PageName) => () =>
  loadPages().then((pages) => ({ Component: pages[name] }));

function ServicesSectionLayout() {
  usePageTitle(t`Services`);

  return <Outlet />;
}

/** The routes under `services`: the list of services; each needs an admin. */
export function getServiceRoutes(IsAdmin: ComponentType) {
  return (
    <Route element={<IsAdmin />}>
      <Route element={<ServicesSectionLayout />}>
        <Route index lazy={page("HttpServiceListPage")} />
      </Route>
    </Route>
  );
}
