import { useDisclosure } from "@mantine/hooks";
import { useMemo } from "react";
import { t } from "ttag";

import { isExamplesCollection } from "metabase/common/collections/utils";
import { Tree } from "metabase/common/components/tree";
import { AddDataModal } from "metabase/nav/components/AddDataModal";
import {
  SidebarCollectionLink,
  SidebarLink,
} from "metabase/nav/components/SidebarItems";
import { useCloseNavbarOnSmallScreen } from "metabase/nav/hooks";
import * as Urls from "metabase/urls";

import {
  trackAddDataModalOpened,
  trackOnboardingChecklistOpened,
} from "../analytics";
import {
  useCanAddData,
  useNavbarCollectionTree,
  useSelectedItems,
} from "../hooks";

export function GettingStartedTab() {
  const tree = useNavbarCollectionTree();
  const examplesCollection = useMemo(
    () => tree.find(isExamplesCollection),
    [tree],
  );
  const selectedItems = useSelectedItems();
  const handleItemSelect = useCloseNavbarOnSmallScreen();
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
          onSelect={handleItemSelect}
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
