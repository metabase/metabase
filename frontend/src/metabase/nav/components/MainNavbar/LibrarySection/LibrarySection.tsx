import { t } from "ttag";

import { CollapseSection } from "metabase/common/components/CollapseSection";
import ErrorBoundary from "metabase/common/components/ErrorBoundary";
import { useUserSetting } from "metabase/settings";
import type { CollectionItem } from "metabase-types/api";

import { SidebarHeading } from "../../SidebarHeading";
import { SidebarSection } from "../../SidebarSection";
import { CollectionTree } from "../CollectionTree";
import type { CollectionTreeSelection } from "../types";

type LibrarySectionProps = {
  libraryCollections: CollectionItem[];
  treeSelection: CollectionTreeSelection;
};

export function LibrarySection({
  libraryCollections,
  treeSelection,
}: LibrarySectionProps) {
  const [isExpanded = true, setIsExpanded] = useUserSetting(
    "expand-library-in-nav",
  );

  if (libraryCollections.length === 0) {
    return null;
  }

  return (
    <SidebarSection>
      <ErrorBoundary>
        <CollapseSection
          header={<SidebarHeading>{t`Library`}</SidebarHeading>}
          initialState={isExpanded ? "expanded" : "collapsed"}
          iconPosition="right"
          iconSize={8}
          role="section"
          aria-label={t`Library`}
          onToggle={setIsExpanded}
        >
          <CollectionTree
            collections={libraryCollections}
            treeSelection={treeSelection}
            aria-label="library-collection-tree"
          />
        </CollapseSection>
      </ErrorBoundary>
    </SidebarSection>
  );
}
