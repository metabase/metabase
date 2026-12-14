import { AppBarContainer } from "metabase/app/nav/AppBar";
import { Outlet } from "metabase/router";

/** A route layout that renders the app bar above the page, as the app does */
export const TestAppBarLayout = () => (
  <>
    <AppBarContainer />
    <Outlet />
  </>
);
