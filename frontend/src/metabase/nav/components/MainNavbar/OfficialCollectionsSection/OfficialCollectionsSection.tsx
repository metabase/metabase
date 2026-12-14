import { useDisclosure } from "@mantine/hooks";
import { useMemo } from "react";
import { t } from "ttag";

import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import CreateCollectionModal from "metabase/common/collections/containers/CreateCollectionModal";
import { CollapseSection } from "metabase/common/components/CollapseSection";
import ErrorBoundary from "metabase/common/components/ErrorBoundary";
import { getIsCurrentWorktreeReadOnly } from "metabase/common/remote-sync/selectors";
import { getUserIsAdmin } from "metabase/current-user";
import { useSelector } from "metabase/redux";
import { getIsRemoteSyncEnabled, useUserSetting } from "metabase/settings";
import { ActionIcon, Icon, Tooltip } from "metabase/ui";
import type { CollectionItem } from "metabase-types/api";

import { SidebarHeading } from "../../SidebarHeading";
import { SidebarSection } from "../../SidebarSection";
import { CollectionTree } from "../CollectionTree";
import { trackNewCollectionFromNavInitiated } from "../analytics";
import type { CollectionTreeSelection } from "../types";

import { getOfficialCollections } from "./utils";

type OfficialCollectionsSectionProps = {
  rootCollections: CollectionItem[];
  treeSelection: CollectionTreeSelection;
};

export function OfficialCollectionsSection({
  rootCollections,
  treeSelection,
}: OfficialCollectionsSectionProps) {
  const isAdmin = useSelector(getUserIsAdmin);
  const isReadOnly = useSelector(getIsCurrentWorktreeReadOnly);
  const isRemoteSyncEnabled = useSelector(getIsRemoteSyncEnabled);
  const [isExpanded = true, setIsExpanded] = useUserSetting(
    "expand-official-collections-in-nav",
  );
  const [isModalOpened, modal] = useDisclosure(false);
  const canCreateCollection = isAdmin && !isReadOnly;
  const collections = useMemo(
    () => getOfficialCollections({ rootCollections, isRemoteSyncEnabled }),
    [rootCollections, isRemoteSyncEnabled],
  );

  if (collections.length === 0) {
    return null;
  }

  const handleNewCollectionClick = () => {
    trackNewCollectionFromNavInitiated();
    modal.open();
  };

  return (
    <SidebarSection>
      <ErrorBoundary>
        <CollapseSection
          header={<SidebarHeading>{t`Official collections`}</SidebarHeading>}
          initialState={isExpanded ? "expanded" : "collapsed"}
          iconPosition="right"
          iconSize={8}
          role="section"
          aria-label={t`Official collections`}
          onToggle={setIsExpanded}
          rightAction={
            canCreateCollection ? (
              <Tooltip label={t`Create a new official collection`}>
                <ActionIcon
                  variant="subtle"
                  aria-label={t`Create a new official collection`}
                  onClick={handleNewCollectionClick}
                >
                  <Icon name="add" />
                </ActionIcon>
              </Tooltip>
            ) : null
          }
        >
          <CollectionTree
            collections={collections}
            treeSelection={treeSelection}
            aria-label="official-collection-tree"
          />
        </CollapseSection>
      </ErrorBoundary>
      {isModalOpened && (
        <CreateCollectionModal
          collectionId={ROOT_COLLECTION.id}
          isRemoteSynced
          onClose={modal.close}
        />
      )}
    </SidebarSection>
  );
}
