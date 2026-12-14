import { useDisclosure } from "@mantine/hooks";
import { useMemo } from "react";
import { t } from "ttag";

import CreateCollectionModal from "metabase/common/collections/containers/CreateCollectionModal";
import { CollapseSection } from "metabase/common/components/CollapseSection";
import ErrorBoundary from "metabase/common/components/ErrorBoundary";
import { useShowOtherUsersCollections } from "metabase/common/hooks/use-show-other-users-collections";
import { getIsDefaultWorktree } from "metabase/common/remote-sync/selectors";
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
import {
  getIsRemoteSyncEnabled,
  getIsSyncedContentOfficial,
  useUserSetting,
} from "metabase/settings";
import { ActionIcon, Icon, Tooltip } from "metabase/ui";
import * as Urls from "metabase/urls";
import type { Collection, CollectionItem } from "metabase-types/api";

import {
  CollectionTree,
  type CollectionTreeSelection,
} from "../CollectionTree";
import { getOfficialCollections } from "../OfficialCollectionsSection/utils";
import { trackNewCollectionFromNavInitiated } from "../analytics";
import { useIsTenantsActive } from "../hooks";
import type { NavbarSelection } from "../types";

import { getUserTenantCollectionId } from "./selectors";
import { getNavbarCollections } from "./utils";

type CollectionsSectionProps = {
  rootCollection: Collection | undefined;
  rootCollections: CollectionItem[];
  sharedTenantCollections: CollectionItem[];
  hasExternalCollections: boolean;
  navbarSelection: NavbarSelection;
  treeSelection: CollectionTreeSelection;
};

export function CollectionsSection({
  rootCollection,
  rootCollections,
  sharedTenantCollections,
  hasExternalCollections,
  navbarSelection,
  treeSelection,
}: CollectionsSectionProps) {
  const canWriteToCollections = useSelector(getUserCanWriteToCollections);
  const isTenantUser = useSelector(getIsTenantUser);
  const isTenantsActive = useIsTenantsActive();
  const tenantCollectionId = useSelector(getUserTenantCollectionId);
  const showOtherUsersCollections = useShowOtherUsersCollections();
  const isRemoteSyncEnabled = useSelector(getIsRemoteSyncEnabled);
  const isSyncedContentOfficial = useSelector(getIsSyncedContentOfficial);
  const isDefaultWorktree = useSelector(getIsDefaultWorktree);
  const [isExpanded = true, setIsExpanded] = useUserSetting(
    "expand-collections-in-nav",
  );
  const navigate = useNavigate();
  const [isModalOpened, modal] = useDisclosure(false);
  const hasOfficialCollections =
    isSyncedContentOfficial &&
    getOfficialCollections({ rootCollections, isRemoteSyncEnabled }).length > 0;
  const canCreateCollection =
    canWriteToCollections === true &&
    !isTenantUser &&
    (isDefaultWorktree || !hasOfficialCollections);

  const collections = useMemo(
    () =>
      getNavbarCollections({
        rootCollection,
        rootCollections,
        sharedTenantCollections,
        tenantCollectionId,
        isTenantUser: isTenantsActive && isTenantUser,
        isRemoteSyncEnabled,
        isSyncedContentOfficial,
      }),
    [
      rootCollection,
      rootCollections,
      sharedTenantCollections,
      tenantCollectionId,
      isTenantsActive,
      isTenantUser,
      isRemoteSyncEnabled,
      isSyncedContentOfficial,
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
            treeSelection={treeSelection}
            aria-label="collection-tree"
          />
          {showOtherUsersCollections && (
            <SidebarLink
              icon="group"
              url={Urls.otherUsersPersonalCollections()}
              isSelected={navbarSelection.collection?.id === "users"}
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
