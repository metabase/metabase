import { MeasuredSkeleton } from "metabase/common/components/Skeletons";
import type { CollectionId } from "metabase-types/api";

import S from "./CollectionContent.module.css";
import { CollectionContentSample } from "./CollectionContentSample";
import {
  useCollectionHeaderSketch,
  useCollectionItemSketches,
  usePinnedItemSketches,
} from "./hooks";

type CollectionContentSkeletonProps = {
  /** The collection that is loading, when it's known which one it is. */
  collectionId?: CollectionId;
};

/**
 * The collection page while the collection loads. It's drawn as this user last
 * saw the collection, or as a typical collection if they haven't seen it.
 */
export const CollectionContentSkeleton = ({
  collectionId,
}: CollectionContentSkeletonProps) => {
  const { headerSketch } = useCollectionHeaderSketch(collectionId);
  const { pinnedSketches } = usePinnedItemSketches(collectionId);
  const { itemSketches } = useCollectionItemSketches(collectionId);

  return (
    <MeasuredSkeleton className={S.fullHeight}>
      <CollectionContentSample
        headerSketch={headerSketch}
        pinnedSketches={pinnedSketches}
        itemSketches={itemSketches}
      />
    </MeasuredSkeleton>
  );
};
