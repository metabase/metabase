import { t } from "ttag";

import { CollapseSection } from "metabase/common/components/CollapseSection";
import ErrorBoundary from "metabase/common/components/ErrorBoundary";
import {
  SidebarHeading,
  SidebarSection,
} from "metabase/nav/components/Sidebar";
import { useUserSetting } from "metabase/settings";

import { CollectionTree } from "../CollectionTree";

import { useLibraryTree } from "./hooks";

export function LibrarySection() {
  const libraryTree = useLibraryTree();
  const [isExpanded = true, setIsExpanded] = useUserSetting(
    "expand-library-in-nav",
  );

  if (libraryTree.length === 0) {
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
            collections={libraryTree}
            aria-label="library-collection-tree"
          />
        </CollapseSection>
      </ErrorBoundary>
    </SidebarSection>
  );
}
