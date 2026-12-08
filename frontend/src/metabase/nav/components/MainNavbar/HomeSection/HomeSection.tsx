import type { MouseEvent } from "react";
import { t } from "ttag";

import { useIsAtHomepageDashboard } from "metabase/common/hooks/use-is-at-homepage-dashboard";
import { SidebarSection } from "metabase/nav/components/Sidebar";
import { SidebarLink } from "metabase/nav/components/SidebarItems";
import { useCloseNavbarOnSmallScreen } from "metabase/nav/hooks";

import type { NavbarSelection } from "../types";

type HomeSectionProps = {
  navbarSelection: NavbarSelection;
};

export function HomeSection({ navbarSelection }: HomeSectionProps) {
  const isAtHomepageDashboard = useIsAtHomepageDashboard();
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
        isSelected={navbarSelection.nonEntity?.url === "/"}
        icon="home"
        onClick={handleClick}
        url="/"
      >
        {t`Home`}
      </SidebarLink>
    </SidebarSection>
  );
}
