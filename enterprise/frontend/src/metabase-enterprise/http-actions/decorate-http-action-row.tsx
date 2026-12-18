import type { HttpActionRowDecoration } from "metabase/plugins";
import type { HttpActionListItem } from "metabase-types/api";

import { HttpActionStatusBadge } from "./components/HttpActionStatusBadge";
import { HTTP_ACTION_ICON_NAME } from "./utils";

/** How the Data actions tree shows an HTTP action: its icon, a badge when its status isn't OK, and no lock. */
export function decorateHttpActionRow(
  action: HttpActionListItem,
): HttpActionRowDecoration {
  return {
    icon: HTTP_ACTION_ICON_NAME,
    badge:
      action.status !== undefined && action.status.status !== "ok" ? (
        <HttpActionStatusBadge status={action.status} />
      ) : null,
    isLocked: false,
  };
}
