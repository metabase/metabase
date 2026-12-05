import { useDisclosure } from "@mantine/hooks";
import { t } from "ttag";

import { AddDataModal } from "metabase/nav/components/AddDataModal";
import { SidebarHeading } from "metabase/nav/components/Sidebar";
import { SidebarLink } from "metabase/nav/components/SidebarItems";
import { useCloseNavbarOnSmallScreen } from "metabase/nav/hooks";
import { Box } from "metabase/ui";
import * as Urls from "metabase/urls";

import { CollectionTree } from "../CollectionTree";
import { trackAddDataModalOpened } from "../analytics";
import { useDataLinks, useSelectedItems } from "../hooks";

import { useLibraryTree } from "./hooks";

export function DataTab() {
  const links = useDataLinks();
  const libraryTree = useLibraryTree();
  const selectedItems = useSelectedItems();
  const handleItemSelect = useCloseNavbarOnSmallScreen();
  const [isAddDataModalOpened, addDataModal] = useDisclosure(false);
  const selectedUrl = selectedItems.nonEntity?.url;

  const handleAddDataClick = () => {
    trackAddDataModalOpened("left-nav");
    addDataModal.open();
  };

  return (
    <>
      {links.hasAddDataButton && (
        <SidebarLink
          icon="add"
          onClick={handleAddDataClick}
          data-testid="main-navbar-add-data-button"
        >
          {t`Add data`}
        </SidebarLink>
      )}
      {links.hasDatabasesLink && (
        <SidebarLink
          icon="database"
          url={Urls.browseDatabases()}
          isSelected={selectedUrl?.startsWith(Urls.browseDatabases())}
          onClick={handleItemSelect}
          aria-label={t`Browse databases`}
          data-testid="main-navbar-databases-link"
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
          data-testid="main-navbar-models-link"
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
          data-testid="main-navbar-metrics-link"
        >
          {t`Metrics`}
        </SidebarLink>
      )}
      {libraryTree.length > 0 && (
        <Box
          role="section"
          aria-label={t`Library`}
          mt="lg"
          data-testid="main-navbar-library"
        >
          <SidebarHeading mb="sm">{t`Library`}</SidebarHeading>
          <CollectionTree
            collections={libraryTree}
            aria-label="library-collection-tree"
          />
        </Box>
      )}
      <AddDataModal
        opened={isAddDataModalOpened}
        onClose={addDataModal.close}
      />
    </>
  );
}
