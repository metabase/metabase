import cx from "classnames";
import type { ReactNode } from "react";

import { Box, Center } from "metabase/ui";

import { PreviewRefreshButton } from "../PreviewRefreshButton";

import S from "./OutdatedPreview.module.css";

type OutdatedPreviewProps = {
  children?: ReactNode;
  isLoading?: boolean;
  onRefresh?: () => void;
};

/** The last result, dimmed in place, under a button that refreshes it. */
export function OutdatedPreview({
  children,
  isLoading = false,
  onRefresh,
}: OutdatedPreviewProps) {
  const hasContent = children !== undefined && children !== null;
  return (
    <Box
      className={cx(S.root, { [S.empty]: !hasContent })}
      aria-busy={isLoading}
      data-testid="custom-column-preview-outdated"
    >
      {hasContent && (
        <Box className={S.rows} inert>
          {children}
        </Box>
      )}
      <Center className={S.refreshLayer}>
        <PreviewRefreshButton
          className={S.refreshButton}
          isLoading={isLoading}
          onClick={onRefresh}
        />
      </Center>
    </Box>
  );
}
