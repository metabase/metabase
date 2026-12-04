import { useDisclosure } from "@mantine/hooks";
import { t } from "ttag";

import type { CollectionTreeItem } from "metabase/common/collections/utils";
import { Tree } from "metabase/common/components/tree";
import { AddDataModal } from "metabase/nav/components/AddDataModal";
import {
  SidebarCollectionLink,
  SidebarLink,
} from "metabase/nav/components/SidebarItems";
import * as Urls from "metabase/urls";

import {
  trackAddDataModalOpened,
  trackOnboardingChecklistOpened,
} from "../analytics";
import { useCanAddData } from "../hooks";
import type { SelectedItems } from "../types";

type GettingStartedTabProps = {
  examplesCollection: CollectionTreeItem | undefined;
  selectedItems: SelectedItems;
  onItemSelect: () => void;
};

export function GettingStartedTab({
  examplesCollection,
  selectedItems,
  onItemSelect,
}: GettingStartedTabProps) {
  const canAddData = useCanAddData();
  const [isAddDataModalOpened, addDataModal] = useDisclosure(false);

  const handleAddDataClick = () => {
    trackAddDataModalOpened("getting-started");
    addDataModal.open();
  };

  return (
    <>
      {canAddData && (
        <SidebarLink icon="add_data" onClick={handleAddDataClick}>
          {t`Add your data`}
        </SidebarLink>
      )}
      <SidebarLink
        icon="learn"
        url={Urls.gettingStarted()}
        isSelected={selectedItems.nonEntity?.url === Urls.gettingStarted()}
        onClick={() => trackOnboardingChecklistOpened()}
      >
        {/* eslint-disable-next-line metabase/no-literal-metabase-strings -- We only show this to non-whitelabelled instances */}
        {t`How to use Metabase`}
      </SidebarLink>
      {examplesCollection && (
        <Tree
          data={[examplesCollection]}
          selectedId={selectedItems.collection?.id}
          onSelect={onItemSelect}
          TreeNode={SidebarCollectionLink}
          role="tree"
          aria-label="examples-collection-tree"
        />
      )}
      <AddDataModal
        opened={isAddDataModalOpened}
        onClose={addDataModal.close}
      />
    </>
  );
}
