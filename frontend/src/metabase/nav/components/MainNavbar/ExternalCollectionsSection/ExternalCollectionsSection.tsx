import { useDisclosure } from "@mantine/hooks";
import { t } from "ttag";

import { useCreateCollectionMutation } from "metabase/api";
import { CreateCollectionForm } from "metabase/common/collections/components/CreateCollectionForm";
import type { CreateCollectionProperties } from "metabase/common/collections/components/CreateCollectionForm/CreateCollectionForm";
import { getUserIsAdmin } from "metabase/current-user";
import { useSelector } from "metabase/redux";
import { ActionIcon, Flex, Icon, Modal, Tooltip } from "metabase/ui";
import * as Urls from "metabase/urls";
import type { CollectionItem } from "metabase-types/api";

import { SidebarHeading } from "../../SidebarHeading";
import { SidebarLink } from "../../SidebarLink";
import { SidebarSection } from "../../SidebarSection";
import { CollectionTree } from "../CollectionTree";
import type { CollectionTreeSelection } from "../types";

type ExternalCollectionsSectionProps = {
  hasExternalCollections: boolean;
  sharedTenantCollections: CollectionItem[];
  canCreateSharedCollection: boolean;
  canAccessTenantSpecificCollections: boolean;
  treeSelection: CollectionTreeSelection;
};

export function ExternalCollectionsSection({
  hasExternalCollections,
  ...props
}: ExternalCollectionsSectionProps) {
  if (!hasExternalCollections) {
    return null;
  }

  return <ExternalCollectionsContent {...props} />;
}

type ExternalCollectionsContentProps = {
  sharedTenantCollections: CollectionItem[];
  canCreateSharedCollection: boolean;
  canAccessTenantSpecificCollections: boolean;
  treeSelection: CollectionTreeSelection;
};

function ExternalCollectionsContent({
  sharedTenantCollections,
  canCreateSharedCollection,
  canAccessTenantSpecificCollections,
  treeSelection,
}: ExternalCollectionsContentProps) {
  const isAdmin = useSelector(getUserIsAdmin);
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
          collections={sharedTenantCollections}
          treeSelection={treeSelection}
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
