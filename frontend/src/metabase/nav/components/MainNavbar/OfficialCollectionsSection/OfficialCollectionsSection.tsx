import { useMemo } from "react";
import { t } from "ttag";

import { CollapseSection } from "metabase/common/components/CollapseSection";
import ErrorBoundary from "metabase/common/components/ErrorBoundary";
import {
  SidebarHeading,
  SidebarSection,
} from "metabase/nav/components/Sidebar";
import { useSelector } from "metabase/redux";
import { getIsRemoteSyncEnabled, useUserSetting } from "metabase/settings";
import type { CollectionItem } from "metabase-types/api";

import {
  CollectionTree,
  type CollectionTreeSelection,
} from "../CollectionTree";

import { getOfficialCollections } from "./utils";

type OfficialCollectionsSectionProps = {
  rootCollections: CollectionItem[];
  treeSelection: CollectionTreeSelection;
};

export function OfficialCollectionsSection({
  rootCollections,
  treeSelection,
}: OfficialCollectionsSectionProps) {
  const isRemoteSyncEnabled = useSelector(getIsRemoteSyncEnabled);
  const [isExpanded = true, setIsExpanded] = useUserSetting(
    "expand-official-collections-in-nav",
  );
  const collections = useMemo(
    () => getOfficialCollections({ rootCollections, isRemoteSyncEnabled }),
    [rootCollections, isRemoteSyncEnabled],
  );

  if (collections.length === 0) {
    return null;
  }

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
        >
          <CollectionTree
            collections={collections}
            treeSelection={treeSelection}
            aria-label="official-collection-tree"
          />
        </CollapseSection>
      </ErrorBoundary>
    </SidebarSection>
  );
}
