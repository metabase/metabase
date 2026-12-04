import type { ListCollectionItemsRequest } from "metabase-types/api";

import type { NavbarTabId } from "./types";

export const DEFAULT_NAVBAR_TAB_ID: NavbarTabId = "collections";

export const NAVBAR_TAB_PANEL_ID = "main-navbar-tab-panel";

export const ROOT_COLLECTIONS_REQUEST: ListCollectionItemsRequest = {
  id: "root",
  models: ["collection"],
  "include-library": true,
  "include-personal-collection": true,
};

export const SHARED_TENANT_ROOT_COLLECTIONS_REQUEST: ListCollectionItemsRequest =
  {
    id: "root",
    models: ["collection"],
    namespace: "shared-tenant-collection",
  };
