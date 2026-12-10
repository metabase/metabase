import { useDisclosure } from "@mantine/hooks";
import { useMemo } from "react";
import { t } from "ttag";

import { isExamplesCollection } from "metabase/common/collections/utils";
import ErrorBoundary from "metabase/common/components/ErrorBoundary";
import CS from "metabase/css/core/index.css";
import { AddDataModal } from "metabase/nav/components/AddDataModal";
import {
  SidebarHeading,
  SidebarSection,
} from "metabase/nav/components/Sidebar";
import { SidebarLink } from "metabase/nav/components/SidebarItems";
import { useSelector } from "metabase/redux";
import {
  getCanAccessOnboardingPage,
  getIsNewInstance,
} from "metabase/selectors/onboarding";
import { Collapse, Group, Icon, UnstyledButton } from "metabase/ui";
import * as Urls from "metabase/urls";
import type { CollectionItem } from "metabase-types/api";

import {
  CollectionTree,
  type CollectionTreeSelection,
} from "../CollectionTree";
import {
  trackAddDataModalOpened,
  trackOnboardingChecklistOpened,
} from "../analytics";
import type { NavbarSelection } from "../types";

type GettingStartedSectionProps = {
  rootCollections: CollectionItem[];
  canAddData: boolean;
  navbarSelection: NavbarSelection;
  treeSelection: CollectionTreeSelection;
};

export function GettingStartedSection(props: GettingStartedSectionProps) {
  const isNewInstance = useSelector(getIsNewInstance);
  const canAccessOnboarding = useSelector(getCanAccessOnboardingPage);

  if (!isNewInstance || !canAccessOnboarding) {
    return null;
  }

  return (
    <SidebarSection>
      <ErrorBoundary>
        <GettingStartedContent {...props} />
      </ErrorBoundary>
    </SidebarSection>
  );
}

function GettingStartedContent({
  rootCollections,
  canAddData,
  navbarSelection,
  treeSelection,
}: GettingStartedSectionProps) {
  const examplesCollection = rootCollections.find(isExamplesCollection);
  const examplesCollections = useMemo(
    () => (examplesCollection ? [examplesCollection] : []),
    [examplesCollection],
  );
  const [isOpened, { toggle }] = useDisclosure(true);
  const [isAddDataModalOpened, addDataModal] = useDisclosure(false);

  const handleAddDataClick = () => {
    trackAddDataModalOpened("getting-started");
    addDataModal.open();
  };

  return (
    <div aria-selected={isOpened} role="tab">
      <Group
        align="center"
        gap="sm"
        onClick={toggle}
        component={UnstyledButton}
        c="text-secondary"
        mb="sm"
        className={CS.cursorPointer}
      >
        <SidebarHeading>{t`Getting Started`}</SidebarHeading>
        <Icon name={isOpened ? "chevrondown" : "chevronright"} size={8} />
      </Group>
      <Collapse
        expanded={isOpened}
        transitionDuration={0}
        keepMounted={false}
        role="tabpanel"
        aria-expanded={isOpened}
      >
        {canAddData && (
          <SidebarLink icon="add_data" onClick={handleAddDataClick}>
            {t`Add your data`}
          </SidebarLink>
        )}
        <SidebarLink
          icon="learn"
          url={Urls.gettingStarted()}
          isSelected={navbarSelection.nonEntity?.url === Urls.gettingStarted()}
          onClick={() => trackOnboardingChecklistOpened()}
        >
          {/* eslint-disable-next-line metabase/no-literal-metabase-strings -- We only show this to non-whitelabelled instances */}
          {t`How to use Metabase`}
        </SidebarLink>
        <CollectionTree
          collections={examplesCollections}
          treeSelection={treeSelection}
          aria-label="examples-collection-tree"
        />
      </Collapse>
      <AddDataModal
        opened={isAddDataModalOpened}
        onClose={addDataModal.close}
      />
    </div>
  );
}
