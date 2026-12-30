import { type ReactNode, memo } from "react";

import ErrorBoundary from "metabase/common/components/ErrorBoundary";
import { Box } from "metabase/ui";

import { AREA_LAYOUT_CONTENT_PADDING_X } from "../../constants";

type AreaLayoutContentProps = {
  children?: ReactNode;
  /** Drops the content padding so a page can use the whole area, for editors
   * that put a panel and a live preview side by side. Mirrors `fullWidth` on
   * `AdminSettingsLayout`. */
  fullWidth?: boolean;
};

export const AreaLayoutContent = memo(function AreaLayoutContent({
  children,
  fullWidth = false,
}: AreaLayoutContentProps) {
  return (
    <Box
      h="100%"
      px={fullWidth ? 0 : AREA_LAYOUT_CONTENT_PADDING_X}
      py={fullWidth ? 0 : "1.5rem"}
      style={{ overflowY: "auto" }}
    >
      <ErrorBoundary>{children}</ErrorBoundary>
    </Box>
  );
});
