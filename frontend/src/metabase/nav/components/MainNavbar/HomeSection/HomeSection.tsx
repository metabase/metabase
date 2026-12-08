import type { MouseEvent } from "react";
import { t } from "ttag";

import { useIsAtHomepageDashboard } from "metabase/common/hooks/use-is-at-homepage-dashboard";
import { SidebarSection } from "metabase/nav/components/Sidebar";
import { SidebarLink } from "metabase/nav/components/SidebarItems";
import { useCloseNavbarOnSmallScreen } from "metabase/nav/hooks";

import { useSelectedItems } from "../hooks";

export function HomeSection() {
  const isAtHomepageDashboard = useIsAtHomepageDashboard();
  const selectedItems = useSelectedItems();
  const handleItemSelect = useCloseNavbarOnSmallScreen();

  const handleClick = (event: MouseEvent) => {
    if (isAtHomepageDashboard) {
      event.preventDefault();
    }
    handleItemSelect();
  };

  return (
    <SidebarSection>
      <SidebarLink
        isSelected={selectedItems.nonEntity?.url === "/"}
        icon="home"
        onClick={handleClick}
        url="/"
      >
        {t`Home`}
      </SidebarLink>
    </SidebarSection>
  );
}
