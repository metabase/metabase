import type { ReactNode } from "react";

import ErrorBoundary from "metabase/common/components/ErrorBoundary";

import { CustomColumnPreviewError } from "./CustomColumnPreview";

type CustomColumnPreviewBoundaryProps = {
  hasCrashed: boolean;
  onCrash: () => void;
  children: ReactNode;
};

/**
 * Shows the preview error instead of a preview that crashed. The caller decides how long
 * the crash lasts, so that a new run can show the preview again without a new key on the
 * step preview. The preview mounts again after a crash, without its last rows.
 */
export function CustomColumnPreviewBoundary({
  hasCrashed,
  onCrash,
  children,
}: CustomColumnPreviewBoundaryProps) {
  if (hasCrashed) {
    return <CustomColumnPreviewError />;
  }
  return <ErrorBoundary onError={onCrash}>{children}</ErrorBoundary>;
}
