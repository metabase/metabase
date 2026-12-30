import cx from "classnames";
import { t } from "ttag";

import { getErrorMessage } from "metabase/api/utils";
import CS from "metabase/css/core/index.css";
import type { Dataset } from "metabase-types/api";

export const PREVIEW_BOX_CLASS_NAME = cx(
  CS.bordered,
  CS.shadowed,
  CS.rounded,
  CS.bgWhite,
);

export function getPreviewErrorMessage(
  error: unknown,
  result: Dataset | null,
): string | null {
  const errorPayload = error || result?.error;
  return errorPayload
    ? getErrorMessage(errorPayload, t`Could not fetch preview`)
    : null;
}
