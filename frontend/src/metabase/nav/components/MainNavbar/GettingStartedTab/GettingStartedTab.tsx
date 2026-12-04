import { useDisclosure } from "@mantine/hooks";
import { useMemo } from "react";
import { t } from "ttag";

import { useListCollectionItemsQuery } from "metabase/api";
import { isExamplesCollection } from "metabase/common/collections/utils";
import { AddDataModal } from "metabase/nav/components/AddDataModal";
import { SidebarLink } from "metabase/nav/components/SidebarItems";
import * as Urls from "metabase/urls";

import { CollectionTree } from "../CollectionTree";
import {
  trackAddDataModalOpened,
  trackOnboardingChecklistOpened,
} from "../analytics";
import { ROOT_COLLECTIONS_REQUEST } from "../constants";
import { useCanAddData, useSelectedItems } from "../hooks";

export function GettingStartedTab() {
  const { examplesCollection } = useListCollectionItemsQuery(
    ROOT_COLLECTIONS_REQUEST,
    {
      selectFromResult: ({ data }) => ({
        examplesCollection: data?.data.find(isExamplesCollection),
      }),
    },
  );
  const examplesCollections = useMemo(
    () => (examplesCollection ? [examplesCollection] : []),
    [examplesCollection],
  );
  const selectedItems = useSelectedItems();
  const canAddData = useCanAddData();
  const [isAddDataModalOpened, addDataModal] = useDisclosure(false);

  const handleAddDataClick = () => {
    trackAddDataModalOpened("getting-started");
    addDataModal.open();
  };

  return (
    <>
      {canAddData && (
        <SidebarLink
          icon="add_data"
          onClick={handleAddDataClick}
          data-testid="main-navbar-add-your-data-button"
        >
          {t`Add your data`}
        </SidebarLink>
      )}
      <SidebarLink
        icon="learn"
        url={Urls.gettingStarted()}
        isSelected={selectedItems.nonEntity?.url === Urls.gettingStarted()}
        onClick={() => trackOnboardingChecklistOpened()}
        data-testid="main-navbar-how-to-use-link"
      >
        {/* eslint-disable-next-line metabase/no-literal-metabase-strings -- We only show this to non-whitelabelled instances */}
        {t`How to use Metabase`}
      </SidebarLink>
      <CollectionTree
        collections={examplesCollections}
        aria-label="examples-collection-tree"
      />
      <AddDataModal
        opened={isAddDataModalOpened}
        onClose={addDataModal.close}
      />
    </>
  );
}
