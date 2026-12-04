import { t } from "ttag";

import { getUserIsAdmin } from "metabase/current-user";
import { SidebarLink } from "metabase/nav/components/SidebarItems";
import { useSelector } from "metabase/redux";
import { matchPath, useLocation } from "metabase/router";
import * as Urls from "metabase/urls";
import { useListDataAppsQuery } from "metabase-enterprise/api";

import { useCrossOriginDataAppHref } from "../host/lib/get-cross-origin-data-app-href";
import { isDataAppOpenable } from "../utils";

import { trackDataAppGuideOpened } from "./analytics";

export function useIsDataAppsNavbarSectionVisible(): boolean {
  const isAdmin = useSelector(getUserIsAdmin);
  const { data: dataApps = [], isLoading } = useListDataAppsQuery();

  return !isLoading && (isAdmin || dataApps.some(isDataAppOpenable));
}

export function DataAppsNavbarSection({
  onItemSelect,
}: {
  onItemSelect: () => void;
}) {
  const isAdmin = useSelector(getUserIsAdmin);
  const { pathname } = useLocation();
  const { data: allDataApps = [] } = useListDataAppsQuery();
  const dataApps = allDataApps.filter(isDataAppOpenable);
  const getCrossOriginHref = useCrossOriginDataAppHref();
  const isGuideOpen = matchPath(Urls.dataAppsGuide(), pathname) !== null;

  const handleGuideOpen = () => {
    trackDataAppGuideOpened();
    onItemSelect();
  };

  return (
    <>
      {dataApps.map((dataApp) => (
        <SidebarLink
          key={dataApp.slug}
          icon="app"
          onClick={onItemSelect}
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
          isSelected={isGuideOpen}
          onClick={handleGuideOpen}
        >
          {t`Guide`}
        </SidebarLink>
      )}
    </>
  );
}
