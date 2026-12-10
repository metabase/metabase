import { getUser } from "metabase/current-user";
import type { State } from "metabase/redux/store";
import type { CollectionId } from "metabase-types/api";

export const getUserTenantCollectionId = (
  state: State,
): CollectionId | null | undefined => getUser(state)?.tenant_collection_id;
