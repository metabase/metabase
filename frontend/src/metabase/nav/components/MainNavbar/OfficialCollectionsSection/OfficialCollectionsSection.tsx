import { useMemo } from "react";
import { t } from "ttag";

import { useListCollectionItemsQuery } from "metabase/api";
import { CollapseSection } from "metabase/common/components/CollapseSection";
import ErrorBoundary from "metabase/common/components/ErrorBoundary";
import {
  SidebarHeading,
  SidebarSection,
} from "metabase/nav/components/Sidebar";
import { PLUGIN_LIBRARY } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { getIsRemoteSyncEnabled } from "metabase/settings";

import { CollectionTree } from "../CollectionTree";
import { ROOT_COLLECTIONS_REQUEST } from "../constants";

import { getOfficialCollections } from "./utils";

export function OfficialCollectionsSection() {
  const isRemoteSyncEnabled = useSelector(getIsRemoteSyncEnabled);
  const { data: libraryCollection } = PLUGIN_LIBRARY.useGetLibraryCollection();
  const { data: rootCollections } = useListCollectionItemsQuery(
    ROOT_COLLECTIONS_REQUEST,
  );
  const collections = useMemo(
    () =>
      getOfficialCollections({
        libraryCollection,
        rootCollections: rootCollections?.data ?? [],
        isRemoteSyncEnabled,
      }),
    [libraryCollection, rootCollections, isRemoteSyncEnabled],
  );

  if (collections.length === 0) {
    return null;
  }

  return (
    <SidebarSection>
      <ErrorBoundary>
        <CollapseSection
          header={<SidebarHeading>{t`Official collections`}</SidebarHeading>}
          initialState="expanded"
          iconPosition="right"
          iconSize={8}
          role="section"
          aria-label={t`Official collections`}
        >
          <CollectionTree
            collections={collections}
            aria-label="official-collection-tree"
          />
        </CollapseSection>
      </ErrorBoundary>
    </SidebarSection>
  );
}
