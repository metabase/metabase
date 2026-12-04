import { useDisclosure } from "@mantine/hooks";
import { t } from "ttag";

import CreateCollectionModal from "metabase/common/collections/containers/CreateCollectionModal";
import type { CollectionTreeItem } from "metabase/common/collections/utils";
import { Tree } from "metabase/common/components/tree";
import { useShowOtherUsersCollections } from "metabase/common/hooks/use-show-other-users-collections";
import {
  getIsTenantUser,
  getUserCanWriteToCollections,
} from "metabase/current-user";
import {
  SidebarCollectionLink,
  SidebarLink,
} from "metabase/nav/components/SidebarItems";
import { useSelector } from "metabase/redux";
import { useNavigate } from "metabase/router";
import * as Urls from "metabase/urls";
import type { Collection } from "metabase-types/api";

import { trackNewCollectionFromNavInitiated } from "../analytics";
import type { SelectedItems } from "../types";

type CollectionsTabProps = {
  collections: CollectionTreeItem[];
  selectedItems: SelectedItems;
  onItemSelect: () => void;
};

export function CollectionsTab({
  collections,
  selectedItems,
  onItemSelect,
}: CollectionsTabProps) {
  const canWriteToCollections = useSelector(getUserCanWriteToCollections);
  const isTenantUser = useSelector(getIsTenantUser);
  const showOtherUsersCollections = useShowOtherUsersCollections();
  const navigate = useNavigate();
  const [isModalOpened, modal] = useDisclosure(false);
  const canCreateCollection = canWriteToCollections === true && !isTenantUser;

  const handleNewCollectionClick = () => {
    trackNewCollectionFromNavInitiated();
    modal.open();
  };

  const handleCollectionCreate = (collection: Collection) => {
    modal.close();
    navigate(Urls.collection(collection));
  };

  return (
    <>
      {canCreateCollection && (
        <SidebarLink icon="add" onClick={handleNewCollectionClick}>
          {t`New collection`}
        </SidebarLink>
      )}
      <Tree
        data={collections}
        selectedId={selectedItems.collection?.id}
        onSelect={onItemSelect}
        TreeNode={SidebarCollectionLink}
        role="tree"
        aria-label="collection-tree"
      />
      {showOtherUsersCollections && (
        <SidebarLink
          icon="group"
          url={Urls.otherUsersPersonalCollections()}
          isSelected={selectedItems.collection?.id === "users"}
        >
          {t`Other users' personal collections`}
        </SidebarLink>
      )}
      {isModalOpened && (
        <CreateCollectionModal
          onClose={modal.close}
          onCreate={handleCollectionCreate}
        />
      )}
    </>
  );
}
