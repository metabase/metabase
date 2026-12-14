import type { ReactNode } from "react";

import { AppSwitcher } from "metabase/nav/components/AppSwitcher";
import { AreaLayoutContent } from "metabase/nav/components/AreaLayoutContent";
import { AREA_LAYOUT_CONTENT_PADDING_X } from "metabase/nav/constants";
import { Box } from "metabase/ui";

import { SdkReactVersionAlert } from "./SdkReactVersionAlert";

const CONTENT_MAX_WIDTH = "50rem";

type EmbeddingHubContentProps = {
  children?: ReactNode;
  /** The permissions editor is full-width, per the design -- every other hub page caps at 800px. */
  fullWidth?: boolean;
};

export function EmbeddingHubContent({
  children,
  fullWidth = false,
}: EmbeddingHubContentProps) {
  return (
    <Box
      data-testid="embedding-hub-main"
      h="100%"
      bg="background_page-secondary"
      pos="relative"
      style={{ overflow: "hidden" }}
    >
      <Box
        pos="absolute"
        top="1.5rem"
        right={AREA_LAYOUT_CONTENT_PADDING_X}
        bg="background_page-secondary"
        bdrs="50%"
        style={{ zIndex: 10 }}
      >
        <AppSwitcher />
      </Box>
      <AreaLayoutContent fullWidth={fullWidth}>
        {fullWidth ? (
          <>
            <SdkReactVersionAlert />
            {children}
          </>
        ) : (
          <Box
            maw={CONTENT_MAX_WIDTH}
            mx="auto"
            w="100%"
            data-testid="embedding-hub-content-cap"
          >
            <SdkReactVersionAlert />
            {children}
          </Box>
        )}
      </AreaLayoutContent>
    </Box>
  );
}
