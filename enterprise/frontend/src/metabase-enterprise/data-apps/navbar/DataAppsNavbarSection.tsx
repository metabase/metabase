import cx from "classnames";
import { t } from "ttag";

import { CollapseSection } from "metabase/common/components/CollapseSection";
import { getUserIsAdmin } from "metabase/current-user";
import { SidebarHeading } from "metabase/nav/components/SidebarHeading";
import { SidebarLink } from "metabase/nav/components/SidebarLink";
import { SidebarSection } from "metabase/nav/components/SidebarSection";
import { useSelector } from "metabase/redux";
import { matchPath, useLocation } from "metabase/router";
import { useUserSetting } from "metabase/settings";
import { Box } from "metabase/ui";
import * as Urls from "metabase/urls";
import type { DataApp } from "metabase-types/api";

import { useCrossOriginDataAppHref } from "../host/lib/get-cross-origin-data-app-href";
import { isDataAppOpenable } from "../utils";

import { DataAppGuideHeadingLink } from "./DataAppGuideHeadingLink";
import S from "./DataAppsNavbarSection.module.css";
import {
  type DataAppGuideNavLocation,
  trackDataAppGuideOpened,
} from "./analytics";

type DataAppsNavbarSectionProps = {
  dataApps: DataApp[];
  onItemSelect: () => void;
};

export function DataAppsNavbarSection({
  dataApps: allDataApps,
  onItemSelect,
}: DataAppsNavbarSectionProps) {
  const isAdmin = useSelector(getUserIsAdmin);
  const { pathname } = useLocation();
  const dataApps = allDataApps.filter(isDataAppOpenable);
  const getCrossOriginHref = useCrossOriginDataAppHref();
  const [isExpanded = true, setIsExpanded] = useUserSetting(
    "expand-data-apps-in-nav",
  );
  const hasDataApps = dataApps.length > 0;

  if (!hasDataApps && !isAdmin) {
    return null;
  }

  const hasGuideHeadingLink = isAdmin && hasDataApps;
  const isGuideOpen = matchPath(Urls.dataAppsGuide(), pathname) !== null;

  const handleGuideOpen = (location: DataAppGuideNavLocation) => {
    trackDataAppGuideOpened(location);
    onItemSelect();
  };

  return (
    <SidebarSection>
      <Box pos="relative">
        {hasGuideHeadingLink && (
          <DataAppGuideHeadingLink
            className={S.guideHeadingLink}
            onClick={() => handleGuideOpen("nav-heading")}
          />
        )}
        <CollapseSection
          header={<SidebarHeading>{t`Data apps`}</SidebarHeading>}
          headerClass={cx({ [S.headerWithGuideLink]: hasGuideHeadingLink })}
          initialState={isExpanded ? "expanded" : "collapsed"}
          iconPosition="right"
          iconSize={8}
          aria-label={t`Data apps`}
          onToggle={setIsExpanded}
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
              onClick={() => handleGuideOpen("nav-item")}
            >
              {t`Guide`}
            </SidebarLink>
          )}
        </CollapseSection>
      </Box>
    </SidebarSection>
  );
}
