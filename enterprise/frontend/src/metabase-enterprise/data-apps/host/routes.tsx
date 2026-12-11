import type { ComponentType } from "react";

import { Outlet, Route, registerPagePrefetch } from "metabase/router";
import * as Urls from "metabase/urls";

const dataAppLayout = () =>
  import(
    /* webpackChunkName: "data-apps" */ "./components/DataAppLayout/DataAppLayout"
  ).then(({ DataAppLayout }) => ({
    Component: function DataAppLayoutRoute() {
      return (
        <DataAppLayout>
          <Outlet />
        </DataAppLayout>
      );
    },
  }));

const dataAppView = () =>
  import(
    /* webpackChunkName: "data-apps" */ "./components/DataAppView/DataAppView"
  ).then(({ DataAppView }) => ({
    Component: function DataAppViewRoute() {
      return <DataAppView enableUrlMirroring />;
    },
  }));

const dataAppGuidePage = () =>
  import(
    /* webpackChunkName: "data-apps-guide" */ "../guide/DataAppGuidePage"
  ).then(({ DataAppGuidePage }) => ({ Component: DataAppGuidePage }));

/**
 * Called from the licensed branch of `initializePlugin`, so only the pages this
 * instance mounts are registered. The background pass reads the registrations too,
 * and fetching a page nobody can reach would spend a download on nothing.
 */
export function registerDataAppsPagePrefetch(): void {
  registerPagePrefetch(`${Urls.DATA_APP_ROOT_URL}/`, dataAppLayout);
  registerPagePrefetch(`${Urls.DATA_APP_ROOT_URL}/`, dataAppView);
}

/**
 * Data-app host routes. The app pages are open to any signed-in user. The
 * guide is open to admins only.
 *
 * Path can't be `/app/:slug` because the server reserves `/app/*` for static
 * asset serving.
 */
export function getRoutes(IsAdmin: ComponentType) {
  return (
    <>
      <Route path={`${Urls.DATA_APP_URL_SEGMENT}/:slug`} lazy={dataAppLayout}>
        <Route index lazy={dataAppView} />
        {/* Sub-paths under /apps/:slug are owned by the iframe's router.
            Same component — `DataAppView` just keeps the iframe mounted; the URL
            change is mirrored back from inside the iframe via
            `history.replaceState`. */}
        <Route path="*" lazy={dataAppView} />
      </Route>
      <Route path={Urls.DATA_APPS_GUIDE_URL_SEGMENT} element={<IsAdmin />}>
        <Route index lazy={dataAppGuidePage} />
      </Route>
    </>
  );
}
