import { t } from "ttag";

import { CollapseSection } from "metabase/common/components/CollapseSection";
import { ForwardRefLink } from "metabase/common/components/Link";
import {
  SidebarHeading,
  SidebarSection,
} from "metabase/nav/containers/MainNavbar/Sidebar";
import { SidebarLink } from "metabase/nav/containers/MainNavbar/SidebarItems";
import { useMaybeLocation } from "metabase/router";
import { ActionIcon, Icon, Tooltip } from "metabase/ui";
import * as Urls from "metabase/urls";
import { useListDataAppsQuery } from "metabase-enterprise/api";

import { getDataAppGuideTitle } from "../guide/DataAppGuideContent";
import { useCrossOriginDataAppHref } from "../host/lib/get-cross-origin-data-app-href";
import {
  useSimulatedDataApps,
  useSimulatedIsAdmin,
} from "../prototype/prototype-state";
import { getSimulatedDataApps } from "../prototype/simulated-data-apps";

/**
 * The "Data apps" side nav section. It lists the data apps the user can open, and points admins to the guide: with
 * a "Guide" item while there are no data apps, and with a book icon on the heading once there are. Everyone else
 * only sees the section when there are data apps to open.
 */
export function DataAppsNavbarSection({
  onItemSelect,
}: {
  onItemSelect: () => void;
}) {
  const pathname = useMaybeLocation()?.pathname;
  // PROTOTYPE: the prototype controls can swap the real apps for fake ones, and take admin away.
  const { simulation } = useSimulatedDataApps();
  const isAdmin = useSimulatedIsAdmin();
  const { data: realDataApps = [] } = useListDataAppsQuery(undefined, {
    skip: simulation !== "real",
  });
  const dataApps = getSimulatedDataApps(simulation, realDataApps).filter(
    (dataApp) => dataApp.enabled && !dataApp.outdated,
  );
  const getCrossOriginHref = useCrossOriginDataAppHref();

  if (dataApps.length === 0 && !isAdmin) {
    return null;
  }

  return (
    <SidebarSection>
      <CollapseSection
        header={<SidebarHeading>{t`Data apps`}</SidebarHeading>}
        initialState="expanded"
        iconPosition="right"
        iconSize={8}
        aria-label={t`Data apps`}
        rightAction={
          isAdmin && dataApps.length > 0 ? (
            <Tooltip label={getDataAppGuideTitle()}>
              <ActionIcon
                component={ForwardRefLink}
                to={Urls.dataAppsGuide()}
                variant="subtle"
                aria-label={getDataAppGuideTitle()}
                onClick={onItemSelect}
              >
                <Icon name="book_open" />
              </ActionIcon>
            </Tooltip>
          ) : undefined
        }
      >
        {dataApps.length === 0 ? (
          <SidebarLink
            icon="book_open"
            url={Urls.dataAppsGuide()}
            isSelected={pathname === Urls.dataAppsGuide()}
            onClick={onItemSelect}
          >
            {t`Guide`}
          </SidebarLink>
        ) : (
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
        )}
      </CollapseSection>
    </SidebarSection>
  );
}
