import { t } from "ttag";

import { getUserIsAdmin } from "metabase/current-user";
import { SidebarLink } from "metabase/nav/components/SidebarItems";
import { useCloseNavbarOnSmallScreen } from "metabase/nav/hooks";
import { useSelector } from "metabase/redux";
import { matchPath, useLocation } from "metabase/router";
import * as Urls from "metabase/urls";
import { useListDataAppsQuery } from "metabase-enterprise/api";

import { useCrossOriginDataAppHref } from "../host/lib/get-cross-origin-data-app-href";
import { isDataAppOpenable } from "../utils";

import { trackDataAppGuideOpened } from "./analytics";

export function DataAppsNavbarTab() {
  const isAdmin = useSelector(getUserIsAdmin);
  const { pathname } = useLocation();
  const { data: dataApps = [] } = useListDataAppsQuery();
  const getCrossOriginHref = useCrossOriginDataAppHref();
  const handleItemSelect = useCloseNavbarOnSmallScreen();

  const handleGuideClick = () => {
    trackDataAppGuideOpened();
    handleItemSelect();
  };

  return (
    <>
      {dataApps.filter(isDataAppOpenable).map((dataApp) => (
        <SidebarLink
          key={dataApp.slug}
          icon="app"
          onClick={handleItemSelect}
          rel="noopener noreferrer"
          target="_blank"
          url={getCrossOriginHref(dataApp.slug) ?? Urls.dataApp(dataApp.slug)}
        >
          {dataApp.name}
        </SidebarLink>
      ))}
      {isAdmin && (
        <SidebarLink
          icon="book_open"
          url={Urls.dataAppsGuide()}
          isSelected={matchPath(Urls.dataAppsGuide(), pathname) !== null}
          onClick={handleGuideClick}
        >
          {t`Guide`}
        </SidebarLink>
      )}
    </>
  );
}
