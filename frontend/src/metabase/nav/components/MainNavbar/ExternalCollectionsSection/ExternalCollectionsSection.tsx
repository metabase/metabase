import { useDisclosure } from "@mantine/hooks";
import { t } from "ttag";

import { useCreateCollectionMutation } from "metabase/api";
import { CreateCollectionForm } from "metabase/common/collections/components/CreateCollectionForm";
import type { CreateCollectionProperties } from "metabase/common/collections/components/CreateCollectionForm/CreateCollectionForm";
import { getUserIsAdmin } from "metabase/current-user";
import {
  SidebarHeading,
  SidebarSection,
} from "metabase/nav/components/Sidebar";
import { SidebarLink } from "metabase/nav/components/SidebarItems";
import { useSelector } from "metabase/redux";
import { ActionIcon, Flex, Icon, Modal, Tooltip } from "metabase/ui";
import * as Urls from "metabase/urls";

import { CollectionTree } from "../CollectionTree";
import {
  useCanAccessTenantSpecificCollections,
  useCanCreateSharedCollection,
  useHasExternalCollections,
  useSharedTenantCollections,
} from "../hooks";

export function ExternalCollectionsSection() {
  const hasExternalCollections = useHasExternalCollections();

  if (!hasExternalCollections) {
    return null;
  }

  return <ExternalCollectionsContent />;
}

function ExternalCollectionsContent() {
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
    }).unwrap();
    modal.close();
  };

  return (
    <>
      <SidebarSection>
        <Flex
          align="center"
          justify="space-between"
          mb={canCreateSharedCollection ? 0 : "sm"}
        >
          <SidebarHeading>{t`External collections`}</SidebarHeading>
          {canCreateSharedCollection && (
            <Tooltip label={t`Create a shared collection`}>
              <ActionIcon
                variant="subtle"
                c="text-secondary"
                onClick={modal.open}
              >
                <Icon name="add" />
              </ActionIcon>
            </Tooltip>
          )}
        </Flex>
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
      </SidebarSection>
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
