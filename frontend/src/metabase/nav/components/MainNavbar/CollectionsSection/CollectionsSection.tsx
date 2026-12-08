import { useDisclosure } from "@mantine/hooks";
import { useMemo } from "react";
import { t } from "ttag";

import {
  useGetCollectionQuery,
  useListCollectionItemsQuery,
} from "metabase/api";
import CreateCollectionModal from "metabase/common/collections/containers/CreateCollectionModal";
import { CollapseSection } from "metabase/common/components/CollapseSection";
import ErrorBoundary from "metabase/common/components/ErrorBoundary";
import { useShowOtherUsersCollections } from "metabase/common/hooks/use-show-other-users-collections";
import {
  getIsTenantUser,
  getUserCanWriteToCollections,
} from "metabase/current-user";
import {
  SidebarHeading,
  SidebarSection,
} from "metabase/nav/components/Sidebar";
import { SidebarLink } from "metabase/nav/components/SidebarItems";
import { useSelector } from "metabase/redux";
import { useNavigate } from "metabase/router";
import { getIsRemoteSyncEnabled, useUserSetting } from "metabase/settings";
import { ActionIcon, Icon, Tooltip } from "metabase/ui";
import * as Urls from "metabase/urls";
import type { Collection } from "metabase-types/api";

import { CollectionTree, CollectionTreeError } from "../CollectionTree";
import { trackNewCollectionFromNavInitiated } from "../analytics";
import { ROOT_COLLECTIONS_REQUEST } from "../constants";
import {
  useHasExternalCollections,
  useIsTenantsActive,
  useSelectedItems,
  useSharedTenantCollections,
} from "../hooks";

import { getUserTenantCollectionId } from "./selectors";
import { getNavbarCollections } from "./utils";

export function CollectionsSection() {
  const selectedItems = useSelectedItems();
  const canWriteToCollections = useSelector(getUserCanWriteToCollections);
  const isTenantUser = useSelector(getIsTenantUser);
  const isTenantsActive = useIsTenantsActive();
  const hasExternalCollections = useHasExternalCollections();
  const tenantCollectionId = useSelector(getUserTenantCollectionId);
  const sharedTenantCollections = useSharedTenantCollections();
  const showOtherUsersCollections = useShowOtherUsersCollections();
  const isRemoteSyncEnabled = useSelector(getIsRemoteSyncEnabled);
  const { data: rootCollection } = useGetCollectionQuery({ id: "root" });
  const { data: rootCollections, error: rootCollectionsError } =
    useListCollectionItemsQuery(ROOT_COLLECTIONS_REQUEST);
  const [isExpanded = true, setIsExpanded] = useUserSetting(
    "expand-collections-in-nav",
  );
  const navigate = useNavigate();
  const [isModalOpened, modal] = useDisclosure(false);
  const canCreateCollection = canWriteToCollections === true && !isTenantUser;

  const collections = useMemo(
    () =>
      getNavbarCollections({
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
    <SidebarSection>
      <ErrorBoundary>
        <CollapseSection
          header={
            <SidebarHeading>
              {hasExternalCollections
                ? t`Internal Collections`
                : t`Collections`}
            </SidebarHeading>
          }
          initialState={isExpanded ? "expanded" : "collapsed"}
          iconPosition="right"
          iconSize={8}
          onToggle={setIsExpanded}
          rightAction={
            canCreateCollection ? (
              <Tooltip label={t`Create a new collection`}>
                <ActionIcon
                  variant="subtle"
                  aria-label={t`Create a new collection`}
                  onClick={handleNewCollectionClick}
                >
                  <Icon name="add" />
                </ActionIcon>
              </Tooltip>
            ) : null
          }
          role="section"
          aria-label={t`Collections`}
        >
          <CollectionTree
            collections={collections}
            aria-label="collection-tree"
          />
          {rootCollectionsError != null && (
            <CollectionTreeError depth={0} error={rootCollectionsError} />
          )}
          {showOtherUsersCollections && (
            <SidebarLink
              icon="group"
              url={Urls.otherUsersPersonalCollections()}
              isSelected={selectedItems.collection?.id === "users"}
            >
              {t`Other users' personal collections`}
            </SidebarLink>
          )}
        </CollapseSection>
      </ErrorBoundary>
      {isModalOpened && (
        <CreateCollectionModal
          onClose={modal.close}
          onCreate={handleCollectionCreate}
        />
      )}
    </SidebarSection>
  );
}
