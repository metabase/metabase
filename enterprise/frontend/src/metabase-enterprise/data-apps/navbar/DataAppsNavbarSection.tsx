import cx from "classnames";
import { t } from "ttag";

import { CollapseSection } from "metabase/common/components/CollapseSection";
import { getUserIsAdmin } from "metabase/current-user";
import {
  SidebarHeading,
  SidebarSection,
} from "metabase/nav/containers/MainNavbar/Sidebar";
import { SidebarLink } from "metabase/nav/containers/MainNavbar/SidebarItems";
import { useSelector } from "metabase/redux";
import { matchPath, useLocation } from "metabase/router";
import { Box } from "metabase/ui";
import * as Urls from "metabase/urls";
import { useListDataAppsQuery } from "metabase-enterprise/api";

import { useCrossOriginDataAppHref } from "../host/lib/get-cross-origin-data-app-href";
import { isDataAppOpenable } from "../utils";

import { DataAppGuideHeadingLink } from "./DataAppGuideHeadingLink";
import S from "./DataAppsNavbarSection.module.css";
import { trackDataAppGuideOpened } from "./analytics";

export function DataAppsNavbarSection({
  onItemSelect,
}: {
  onItemSelect: () => void;
}) {
  const isAdmin = useSelector(getUserIsAdmin);
  const { pathname } = useLocation();
  const { data: allDataApps } = useListDataAppsQuery();
  const dataApps = allDataApps?.filter(isDataAppOpenable);
  const getCrossOriginHref = useCrossOriginDataAppHref();

  if (!dataApps) {
    return null;
  }

  const hasDataApps = dataApps.length > 0;

  if (!hasDataApps && !isAdmin) {
    return null;
  }

  const hasGuideHeadingLink = isAdmin && hasDataApps;
  const isGuideOpen = matchPath(Urls.dataAppsGuide(), pathname) !== null;

  const handleGuideItemClick = () => {
    trackDataAppGuideOpened("nav-item");
    onItemSelect();
  };

  const handleGuideHeadingLinkClick = () => {
    trackDataAppGuideOpened("nav-heading");
    onItemSelect();
  };

  return (
    <SidebarSection>
      <Box pos="relative">
        {hasGuideHeadingLink && (
          <DataAppGuideHeadingLink
            className={S.guideHeadingLink}
            onClick={handleGuideHeadingLinkClick}
          />
        )}
        <CollapseSection
          header={<SidebarHeading>{t`Data apps`}</SidebarHeading>}
          headerClass={cx({ [S.headerWithGuideLink]: hasGuideHeadingLink })}
          initialState="expanded"
          iconPosition="right"
          iconSize={8}
          aria-label={t`Data apps`}
        >
          {hasDataApps ? (
            dataApps.map((dataApp) => (
              <SidebarLink
                key={dataApp.slug}
                icon="app"
                onClick={onItemSelect}
                rel="noopener noreferrer"
                target="_blank"
                url={
                  getCrossOriginHref(dataApp.slug) ?? Urls.dataApp(dataApp.slug)
                }
              >
                {dataApp.name}
              </SidebarLink>
            ))
          ) : (
            <SidebarLink
              icon="book_open"
              url={Urls.dataAppsGuide()}
              isSelected={isGuideOpen}
              onClick={handleGuideItemClick}
            >
              {t`Guide`}
            </SidebarLink>
          )}
        </CollapseSection>
      </Box>
    </SidebarSection>
  );
}
