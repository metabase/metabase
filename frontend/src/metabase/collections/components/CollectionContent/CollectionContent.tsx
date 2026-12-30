import { useEffect } from "react";

import {
  useGetCollectionQuery,
  useListBookmarksQuery,
  useListDatabasesQuery,
} from "metabase/api";
import { isEditableCollection } from "metabase/common/collections/utils";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { SkeletonSwap } from "metabase/common/components/Skeletons";
import { getUser, getUserIsAdmin } from "metabase/current-user";
import { useSelector } from "metabase/redux";
import { getSetting } from "metabase/settings";
import type { CollectionId } from "metabase-types/api";

import S from "./CollectionContent.module.css";
import { CollectionContentSkeleton } from "./CollectionContentSkeleton";
import { CollectionContentView } from "./CollectionContentView";
import { useCollectionHeaderSketch } from "./hooks";

type CollectionContentProps = {
  collectionId: CollectionId;
};

export function CollectionContent({ collectionId }: CollectionContentProps) {
  const { data: bookmarks, error: bookmarksError } = useListBookmarksQuery();
  const { data: databasesResponse, error: databasesError } =
    useListDatabasesQuery();
  const databases = databasesResponse?.data;

  const {
    data: collection,
    currentData: currentCollection,
    error: collectionError,
  } = useGetCollectionQuery({ id: collectionId });

  const uploadDbId = useSelector(
    (state) => getSetting(state, "uploads-settings")?.db_id,
  );
  const uploadsEnabled = !!uploadDbId;

  const canCreateUploadInDb = !!databases?.find(({ id }) => id === uploadDbId)
    ?.can_upload;

  const isAdmin = useSelector(getUserIsAdmin);
  const currentUser = useSelector(getUser);
  const { rememberHeader } = useCollectionHeaderSketch(collectionId);

  // `data` is still the previous collection while another one loads, and its
  // header isn't this collection's to remember
  useEffect(() => {
    if (currentCollection) {
      rememberHeader(
        currentCollection,
        isEditableCollection(currentCollection, { currentUser }),
      );
    }
  }, [currentCollection, currentUser, rememberHeader]);

  const error = bookmarksError || databasesError || collectionError;

  if (error) {
    return <LoadingAndErrorWrapper error={error} />;
  }

  const isLoading = !bookmarks || !databases || !collection;

  return (
    <SkeletonSwap
      className={S.fullHeight}
      loading={isLoading}
      skeleton={<CollectionContentSkeleton collectionId={collectionId} />}
    >
      {!isLoading && (
        <CollectionContentView
          databases={databases}
          bookmarks={bookmarks}
          collection={collection}
          collectionId={collectionId}
          isAdmin={isAdmin}
          uploadsEnabled={uploadsEnabled}
          canCreateUploadInDb={canCreateUploadInDb}
        />
      )}
    </SkeletonSwap>
  );
}
