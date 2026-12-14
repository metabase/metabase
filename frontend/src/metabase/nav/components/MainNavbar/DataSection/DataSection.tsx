import { useDisclosure } from "@mantine/hooks";
import { c, t } from "ttag";

import { CollapseSection } from "metabase/common/components/CollapseSection";
import ErrorBoundary from "metabase/common/components/ErrorBoundary";
import { AddDataModal } from "metabase/nav/components/AddDataModal";
import { useCloseNavbarOnSmallScreen } from "metabase/nav/hooks";
import { useUserSetting } from "metabase/settings";
import { ActionIcon, Icon, Tooltip } from "metabase/ui";
import * as Urls from "metabase/urls";

import { SidebarHeading } from "../../SidebarHeading";
import { SidebarLink } from "../../SidebarLink";
import { SidebarSection } from "../../SidebarSection";
import { trackAddDataModalOpened } from "../analytics";
import type { DataLinks, NavbarSelection } from "../types";

type DataSectionProps = {
  links: DataLinks;
  navbarSelection: NavbarSelection;
};

export function DataSection({ links, navbarSelection }: DataSectionProps) {
  const handleItemSelect = useCloseNavbarOnSmallScreen();
  const [isExpanded = true, setIsExpanded] = useUserSetting(
    "expand-browse-in-nav",
  );
  const [isAddDataModalOpened, addDataModal] = useDisclosure(false);
  const selectedUrl = navbarSelection.nonEntity?.url;

  const handleAddDataClick = () => {
    trackAddDataModalOpened("left-nav");
    addDataModal.open();
  };

  return (
    <SidebarSection>
      <ErrorBoundary>
        <CollapseSection
          header={
            <SidebarHeading>
              {c("A noun, shown in the sidebar as a navigation link").t`Data`}
            </SidebarHeading>
          }
          initialState={isExpanded ? "expanded" : "collapsed"}
          iconPosition="right"
          iconSize={8}
          onToggle={setIsExpanded}
          rightAction={
            links.hasAddDataButton ? (
              <Tooltip label={t`Add data`}>
                <ActionIcon
                  variant="subtle"
                  aria-label={t`Add data`}
                  onClick={handleAddDataClick}
                >
                  <Icon name="add" />
                </ActionIcon>
              </Tooltip>
            ) : undefined
          }
          role="section"
          aria-label={t`Data`}
        >
          {links.hasDatabasesLink && (
            <SidebarLink
              icon="database"
              url={Urls.browseDatabases()}
              isSelected={selectedUrl?.startsWith(Urls.browseDatabases())}
              onClick={handleItemSelect}
              aria-label={t`Browse databases`}
            >
              {t`Databases`}
            </SidebarLink>
          )}
          {links.hasModelsLink && (
            <SidebarLink
              icon="model"
              url={Urls.browseModels()}
              isSelected={selectedUrl?.startsWith(Urls.browseModels())}
              onClick={handleItemSelect}
              aria-label={t`Browse models`}
            >
              {t`Models`}
            </SidebarLink>
          )}
          {links.hasMetricsLink && (
            <SidebarLink
              icon="metric"
              url={Urls.browseMetrics()}
              isSelected={selectedUrl?.startsWith(Urls.browseMetrics())}
              onClick={handleItemSelect}
              aria-label={t`Browse metrics`}
            >
              {t`Metrics`}
            </SidebarLink>
          )}
        </CollapseSection>
      </ErrorBoundary>
      <AddDataModal
        opened={isAddDataModalOpened}
        onClose={addDataModal.close}
      />
    </SidebarSection>
  );
}
