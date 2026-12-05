import { useDisclosure } from "@mantine/hooks";
import { t } from "ttag";

import { useCreateCollectionMutation } from "metabase/api";
import { CreateCollectionForm } from "metabase/common/collections/components/CreateCollectionForm";
import type { CreateCollectionProperties } from "metabase/common/collections/components/CreateCollectionForm/CreateCollectionForm";
import { getUserIsAdmin } from "metabase/current-user";
import { SidebarLink } from "metabase/nav/components/SidebarItems";
import { useSelector } from "metabase/redux";
import { Modal } from "metabase/ui";
import * as Urls from "metabase/urls";

import { CollectionTree } from "../CollectionTree";
import {
  useCanAccessTenantSpecificCollections,
  useCanCreateSharedCollection,
  useSharedTenantCollections,
} from "../hooks";

export function ExternalCollectionsTab() {
  const isAdmin = useSelector(getUserIsAdmin);
  const sharedTenantCollections = useSharedTenantCollections();
  const { canCreateSharedCollection } = useCanCreateSharedCollection();
  const { canAccessTenantSpecificCollections } =
    useCanAccessTenantSpecificCollections();
  const [createCollection] = useCreateCollectionMutation();
  const [isModalOpened, modal] = useDisclosure(false);

  const handleCollectionCreate = async (values: CreateCollectionProperties) => {
    await createCollection({
      ...values,
      parent_id: null,
      namespace: "shared-tenant-collection",
    });
    modal.close();
  };

  return (
    <>
      {canCreateSharedCollection && (
        <SidebarLink icon="add" onClick={modal.open}>
          {t`New collection`}
        </SidebarLink>
      )}
      <CollectionTree
        collections={sharedTenantCollections ?? []}
        aria-label="tenant-collection-tree"
      />
      {canAccessTenantSpecificCollections && (
        <SidebarLink icon="group" url={Urls.tenantSpecificCollections()}>
          {t`Tenant collections`}
        </SidebarLink>
      )}
      {isAdmin && (
        <SidebarLink icon="group" url={Urls.tenantUsersPersonalCollections()}>
          {t`Tenant users' personal collections`}
        </SidebarLink>
      )}
      <Modal
        density="relaxed"
        opened={isModalOpened}
        title={t`New shared collection`}
        onClose={modal.close}
      >
        <CreateCollectionForm
          showCollectionPicker={false}
          showAuthorityLevelPicker={false}
          onSubmit={handleCollectionCreate}
        />
      </Modal>
    </>
  );
}
