import type { CollectionItemSketch } from "metabase/collections/components/CollectionContent/types";
import { getCollectionSampleItems } from "metabase/collections/components/CollectionContent/utils";
import { CompactPinnedItemCard } from "metabase/common/collections/components/CompactPinnedItemCard";
import { Box, SimpleGrid, rem } from "metabase/ui";

type PinnedItemsSampleProps = {
  /** The pinned items as last seen. */
  pinnedSketches: CollectionItemSketch[];
};

/**
 * The pinned items' cards, laid out as `PinnedItemsGrid` lays them out, drawn
 * from sketches alone, for a measured skeleton to stand in for them.
 */
export function PinnedItemsSample({ pinnedSketches }: PinnedItemsSampleProps) {
  return (
    <Box mb={rem(48)}>
      <SimpleGrid cols={{ base: 1, md: 2, lg: 3 }} spacing="lg">
        {getCollectionSampleItems(pinnedSketches).map((item) => (
          <CompactPinnedItemCard key={item.id} item={item} />
        ))}
      </SimpleGrid>
    </Box>
  );
}
