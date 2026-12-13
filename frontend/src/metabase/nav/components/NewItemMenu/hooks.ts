import { useListDatabasesQuery } from "metabase/api";
import {
  canUserCreateNativeQueries,
  canUserCreateQueries,
  getUserCanWriteToCollections,
} from "metabase/current-user";
import { getHasDatabaseWithJsonEngine } from "metabase/databases/utils/predicates";
import { useUserMetabotPermissions } from "metabase/metabot/hooks";
import { useQuestionFromOptsBuilder } from "metabase/metadata-store";
import { useSelector } from "metabase/redux";
import { getSetting } from "metabase/settings";
import type { CollectionId } from "metabase-types/api";

import { getNativeQuestionUrl, getQuestionUrl } from "./utils";

export function useNewItemMenuData(collectionId: CollectionId | undefined) {
  const { data: databasesResponse } = useListDatabasesQuery();
  const canCreateQueries = useSelector(canUserCreateQueries);
  const canCreateNativeQueries = useSelector(canUserCreateNativeQueries);
  const canWriteToCollections = useSelector(getUserCanWriteToCollections);
  const lastUsedDatabaseId = useSelector((state) =>
    getSetting(state, "last-used-native-database-id"),
  );
  const { hasNlqAccess } = useUserMetabotPermissions();
  const buildQuestion = useQuestionFromOptsBuilder();

  return {
    canCreateQueries,
    canWriteToCollections,
    hasNlqAccess,
    hasDatabaseWithJsonEngine: getHasDatabaseWithJsonEngine(
      databasesResponse?.data ?? [],
    ),
    questionUrl: canCreateQueries
      ? getQuestionUrl(buildQuestion, collectionId)
      : null,
    nativeQuestionUrl: canCreateNativeQueries
      ? getNativeQuestionUrl(buildQuestion, collectionId, lastUsedDatabaseId)
      : null,
  };
}
