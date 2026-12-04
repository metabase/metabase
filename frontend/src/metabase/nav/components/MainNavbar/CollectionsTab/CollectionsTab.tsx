import { useDisclosure } from "@mantine/hooks";
import { useMemo } from "react";
import { t } from "ttag";

import {
  useGetCollectionQuery,
  useListCollectionItemsQuery,
} from "metabase/api";
import CreateCollectionModal from "metabase/common/collections/containers/CreateCollectionModal";
import { useShowOtherUsersCollections } from "metabase/common/hooks/use-show-other-users-collections";
import {
  getIsTenantUser,
  getUserCanWriteToCollections,
} from "metabase/current-user";
import { SidebarLink } from "metabase/nav/components/SidebarItems";
import { useSelector } from "metabase/redux";
import { useNavigate } from "metabase/router";
import { getIsRemoteSyncEnabled } from "metabase/settings";
import * as Urls from "metabase/urls";
import type { Collection } from "metabase-types/api";

import { CollectionTree } from "../CollectionTree";
import { trackNewCollectionFromNavInitiated } from "../analytics";
import { ROOT_COLLECTIONS_REQUEST } from "../constants";
import {
  useIsTenantsActive,
  useSelectedItems,
  useSharedTenantCollections,
} from "../hooks";

import { getUserTenantCollectionId } from "./selectors";
import { getTabCollections } from "./utils";

export function CollectionsTab() {
  const selectedItems = useSelectedItems();
  const canWriteToCollections = useSelector(getUserCanWriteToCollections);
  const isTenantUser = useSelector(getIsTenantUser);
  const isTenantsActive = useIsTenantsActive();
  const tenantCollectionId = useSelector(getUserTenantCollectionId);
  const sharedTenantCollections = useSharedTenantCollections();
  const showOtherUsersCollections = useShowOtherUsersCollections();
  const isRemoteSyncEnabled = useSelector(getIsRemoteSyncEnabled);
  const { data: rootCollection } = useGetCollectionQuery({ id: "root" });
  const { data: rootCollections } = useListCollectionItemsQuery(
    ROOT_COLLECTIONS_REQUEST,
  );
  const navigate = useNavigate();
  const [isModalOpened, modal] = useDisclosure(false);
  const canCreateCollection = canWriteToCollections === true && !isTenantUser;

  const collections = useMemo(
    () =>
      getTabCollections({
        rootCollection,
        rootCollections: rootCollections?.data ?? [],
        sharedTenantCollections,
        tenantCollectionId,
        isTenantUser: isTenantsActive && isTenantUser,
        isRemoteSyncEnabled,
      }),
    [
      rootCollection,
      rootCollections,
      sharedTenantCollections,
      tenantCollectionId,
      isTenantsActive,
      isTenantUser,
      isRemoteSyncEnabled,
    ],
  );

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
        <SidebarLink
          icon="add"
          onClick={handleNewCollectionClick}
          data-testid="main-navbar-new-collection-button"
        >
          {t`New collection`}
        </SidebarLink>
      )}
      <CollectionTree collections={collections} aria-label="collection-tree" />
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
