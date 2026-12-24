import type { ListCollectionItemsRequest } from "metabase-types/api";

export const ROOT_COLLECTIONS_REQUEST: ListCollectionItemsRequest = {
  id: "root",
  models: ["collection"],
  "include-personal-collection": true,
  "include-library": true,
};

export const SHARED_TENANT_ROOT_COLLECTIONS_REQUEST: ListCollectionItemsRequest =
  {
    id: "root",
    models: ["collection"],
    namespace: "shared-tenant-collection",
  };
