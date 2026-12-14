import { t } from "ttag";

import CS from "metabase/css/core/index.css";
import { Flex, Icon, Tooltip } from "metabase/ui";
import { isMac } from "metabase/utils/browser";

import S from "./AppBarToggle.module.css";
import { useAppBarToggle } from "./hooks";

type AppBarToggleProps = {
  isSmallAppBar?: boolean;
  isNavBarEnabled?: boolean;
  isNavBarOpen?: boolean;
  onToggleClick?: () => void;
};

export function AppBarToggle({
  isSmallAppBar,
  isNavBarEnabled,
  isNavBarOpen,
  onToggleClick,
}: AppBarToggleProps) {
  const { disableTooltip, hoverRef, handleToggleClick } = useAppBarToggle({
    onToggleClick,
  });

  if (!isNavBarEnabled) {
    return null;
  }
  return (
    <div ref={hoverRef}>
      <Tooltip
        label={getSidebarTooltipLabel(isNavBarOpen)}
        disabled={isSmallAppBar || disableTooltip}
        withArrow
        offset={-12}
        openDelay={1000}
      >
        <Flex
          component="button"
          className={CS.cursorPointer}
          align="center"
          justify="center"
          w="2.25rem"
          px={0}
          py={isSmallAppBar ? "sm" : "lg"}
          onClick={handleToggleClick}
          data-testid="sidebar-toggle"
          aria-label={t`Toggle sidebar`}
        >
          <Icon className={S.toggleIconDimmed} size={20} name="burger" />
        </Flex>
      </Tooltip>
    </div>
  );
}

function getSidebarTooltipLabel(isNavBarOpen?: boolean) {
  const message = isNavBarOpen ? t`Close sidebar` : t`Open sidebar`;
  const shortcut = isMac() ? "(⌘ + .)" : "(Ctrl + .)";
  return `${message} ${shortcut}`;
}
