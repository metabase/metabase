import { useDisclosure } from "@mantine/hooks";
import { useMemo } from "react";
import { t } from "ttag";

import { Tree } from "metabase/common/components/tree";
import { AddDataModal } from "metabase/nav/components/AddDataModal";
import { SidebarHeading } from "metabase/nav/components/Sidebar";
import {
  SidebarCollectionLink,
  SidebarLink,
} from "metabase/nav/components/SidebarItems";
import { useCloseNavbarOnSmallScreen } from "metabase/nav/hooks";
import { Box } from "metabase/ui";
import * as Urls from "metabase/urls";

import { trackAddDataModalOpened } from "../analytics";
import {
  useDataLinks,
  useNavbarCollectionTree,
  useSelectedItems,
} from "../hooks";
import { getLibraryTree } from "../utils";

export function DataTab() {
  const links = useDataLinks();
  const tree = useNavbarCollectionTree();
  const libraryTree = useMemo(() => getLibraryTree(tree), [tree]);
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
        <SidebarLink icon="add" onClick={handleAddDataClick}>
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
      {libraryTree.length > 0 && (
        <Box role="section" aria-label={t`Library`} mt="lg">
          <SidebarHeading mb="sm">{t`Library`}</SidebarHeading>
          <Tree
            data={libraryTree}
            selectedId={selectedItems.collection?.id}
            onSelect={handleItemSelect}
            TreeNode={SidebarCollectionLink}
            role="tree"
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
