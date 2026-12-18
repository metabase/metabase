import { type ReactNode, memo } from "react";

import ErrorBoundary from "metabase/common/components/ErrorBoundary";
import { Box } from "metabase/ui";

export const CONTENT_PADDING_X = "3.5rem";
const CONTENT_PADDING_Y = "1.5rem";

type AreaContentProps = {
  children?: ReactNode;
  /** Drops the content padding so a page can use the whole area, for editors
   * that put a panel and a live preview side by side. Mirrors `fullWidth` on
   * `AdminSettingsLayout`. */
  fullWidth?: boolean;
  /** PROTOTYPE: overrides the left and right padding. */
  paddingX?: string;
  /** PROTOTYPE: overrides the top padding. */
  paddingTop?: string;
  /** PROTOTYPE: overrides the bottom padding. */
  paddingBottom?: string;
};

export const AreaContent = memo(function AreaContent({
  children,
  fullWidth = false,
  paddingX = CONTENT_PADDING_X,
  paddingTop = CONTENT_PADDING_Y,
  paddingBottom = CONTENT_PADDING_Y,
}: AreaContentProps) {
  return (
    <Box
      h="100%"
      px={fullWidth ? 0 : paddingX}
      pt={fullWidth ? 0 : paddingTop}
      pb={fullWidth ? 0 : paddingBottom}
      style={{ overflowY: "auto" }}
    >
      <ErrorBoundary>{children}</ErrorBoundary>
    </Box>
  );
});
