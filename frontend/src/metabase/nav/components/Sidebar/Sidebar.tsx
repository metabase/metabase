import cx from "classnames";
import type { CSSProperties, ReactNode } from "react";

import { Box } from "metabase/ui";

import { NAV_SIDEBAR_WIDTH } from "../../constants";

import S from "./Sidebar.module.css";

type SidebarCssVariables = CSSProperties & {
  "--sidebar-width": string;
};

type SidebarProps = {
  side: "left" | "right";
  width?: string;
  children?: ReactNode;
  isOpen: boolean;
  "aria-hidden"?: boolean;
  "data-testid"?: string;
  "data-element-id"?: string;
};

export function Sidebar({
  side,
  width = NAV_SIDEBAR_WIDTH,
  children,
  isOpen,
  "aria-hidden": ariaHidden,
  "data-testid": testId,
  "data-element-id": elementId,
}: SidebarProps) {
  const vars: SidebarCssVariables = { "--sidebar-width": width };

  return (
    <Box
      component="aside"
      className={cx(S.sidebar, side === "left" ? S.left : S.right)}
      style={vars}
      flex="0 0 auto"
      aria-hidden={ariaHidden}
      data-testid={testId}
      data-element-id={elementId}
      display={isOpen ? undefined : "none"}
      h="100%"
      bg="background_page-primary"
    >
      {children}
    </Box>
  );
}
