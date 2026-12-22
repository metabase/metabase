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
import { useSetting } from "metabase/settings";
import type { CollectionId } from "metabase-types/api";

import { getNativeQuestionUrl, getQuestionUrl } from "./utils";

type UseNewItemMenuDataOpts = {
  collectionId: CollectionId | undefined;
};

export function useNewItemMenuData({ collectionId }: UseNewItemMenuDataOpts) {
  const { hasDatabaseWithJsonEngine } = useListDatabasesQuery(undefined, {
    selectFromResult: ({ data }) => ({
      hasDatabaseWithJsonEngine: getHasDatabaseWithJsonEngine(data?.data ?? []),
    }),
  });
  const canCreateQueries = useSelector(canUserCreateQueries);
  const canCreateNativeQueries = useSelector(canUserCreateNativeQueries);
  const canWriteToCollections = useSelector(getUserCanWriteToCollections);
  const lastUsedDatabaseId = useSetting("last-used-native-database-id");
  const { hasNlqAccess } = useUserMetabotPermissions();
  const buildQuestion = useQuestionFromOptsBuilder();

  return {
    questionUrl: canCreateQueries
      ? getQuestionUrl({ buildQuestion, collectionId })
      : null,
    nativeQuestionUrl: canCreateNativeQueries
      ? getNativeQuestionUrl({
          buildQuestion,
          collectionId,
          lastUsedDatabaseId,
        })
      : null,
    canCreateQueries,
    canWriteToCollections,
    hasNlqAccess,
    hasDatabaseWithJsonEngine,
  };
}
