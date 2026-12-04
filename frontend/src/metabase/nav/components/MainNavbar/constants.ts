import type { ListCollectionsTreeRequest } from "metabase-types/api";

import type { NavbarTabId } from "./types";

export const DEFAULT_NAVBAR_TAB_ID: NavbarTabId = "collections";

export const NAVBAR_TAB_PANEL_ID = "main-navbar-tab-panel";

export const NAVBAR_COLLECTIONS_REQUEST: ListCollectionsTreeRequest = {
  "exclude-other-user-collections": true,
  "exclude-archived": true,
  "include-library": true,
};

export const SHARED_TENANT_COLLECTIONS_REQUEST: ListCollectionsTreeRequest = {
  namespace: "shared-tenant-collection",
};
