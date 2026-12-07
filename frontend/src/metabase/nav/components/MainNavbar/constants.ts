import type { ListCollectionItemsRequest } from "metabase-types/api";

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
