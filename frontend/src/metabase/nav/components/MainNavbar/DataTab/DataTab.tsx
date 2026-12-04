import { useDisclosure } from "@mantine/hooks";
import { t } from "ttag";

import type { CollectionTreeItem } from "metabase/common/collections/utils";
import { Tree } from "metabase/common/components/tree";
import { AddDataModal } from "metabase/nav/components/AddDataModal";
import { SidebarHeading } from "metabase/nav/components/Sidebar";
import {
  SidebarCollectionLink,
  SidebarLink,
} from "metabase/nav/components/SidebarItems";
import { Box } from "metabase/ui";
import * as Urls from "metabase/urls";

import { trackAddDataModalOpened } from "../analytics";
import type { DataLinks, SelectedItems } from "../types";

type DataTabProps = {
  links: DataLinks;
  libraryTree: CollectionTreeItem[];
  selectedItems: SelectedItems;
  onItemSelect: () => void;
};

export function DataTab({
  links,
  libraryTree,
  selectedItems,
  onItemSelect,
}: DataTabProps) {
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
          onClick={onItemSelect}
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
          onClick={onItemSelect}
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
          onClick={onItemSelect}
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
            onSelect={onItemSelect}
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
