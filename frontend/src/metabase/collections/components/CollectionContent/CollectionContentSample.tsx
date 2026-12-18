import { t } from "ttag";
import _ from "underscore";

import { PinnedItemsSample } from "metabase/collections/components/PinnedItemsGrid/PinnedItemsSample";
import { EditableDescription } from "metabase/common/components/EditableDescription";
import { ItemsTable } from "metabase/common/components/ItemsTable";
import { getVisibleColumnsMap } from "metabase/common/components/ItemsTable/utils";
import { SKELETON_HINTS } from "metabase/common/components/Skeletons";
import { ActionIcon, Box, Flex, Icon, Text, rem } from "metabase/ui";
import type { Collection, IconName } from "metabase-types/api";

import S from "./CollectionContent.module.css";
import { DEFAULT_VISIBLE_COLUMNS_LIST } from "./constants";
import type { CollectionHeaderSketch, CollectionItemSketch } from "./types";
import { getCollectionSampleItems } from "./utils";

const SAMPLE_COLLECTION: Collection = {
  id: -1,
  name: "Marketing analytics",
  description: null,
  can_write: false,
  can_restore: false,
  can_delete: false,
  namespace: null,
  location: "/",
};

const SAMPLE_HEADER_ACTIONS: IconName[] = [
  "add_folder",
  "upload",
  "calendar",
  "bookmark",
  "info",
  "ellipsis",
];

const SAMPLE_VISIBLE_COLUMNS_MAP = getVisibleColumnsMap(
  DEFAULT_VISIBLE_COLUMNS_LIST,
);

type CollectionContentSampleProps = {
  /** The header as last seen. A typical one is drawn without it. */
  headerSketch: CollectionHeaderSketch | undefined;
  /** The pinned items as last seen. None are drawn without them. */
  pinnedSketches: CollectionItemSketch[] | undefined;
  /** The items as last seen. Typical ones are drawn without them. */
  itemSketches: CollectionItemSketch[] | undefined;
};

/**
 * The collection page's header, pinned items and items table, rendered from
 * sketches or sample data alone, for a measured skeleton to stand in for the
 * page with.
 */
export const CollectionContentSample = ({
  headerSketch,
  pinnedSketches,
  itemSketches,
}: CollectionContentSampleProps) => {
  const collection = {
    ...SAMPLE_COLLECTION,
    can_write: headerSketch?.canWrite ?? SAMPLE_COLLECTION.can_write,
  };

  return (
    <Box className={S.root} h="100%" bg="background_page-secondary">
      <Box className={S.main} mx="auto" mah="100%" px="5%" py="lg">
        <Flex
          justify="space-between"
          direction={{ base: "column", sm: "row" }}
          align={{ base: "stretch", sm: "center" }}
          mb="xxl"
          pt={{ base: "xxs", sm: "sm" }}
        >
          <CollectionCaptionSample headerSketch={headerSketch} />
          <Flex mt="sm" gap="sm" style={{ alignSelf: "start" }}>
            {SAMPLE_HEADER_ACTIONS.map((icon) => (
              <ActionIcon key={icon} variant="subtle">
                <Icon name={icon} />
              </ActionIcon>
            ))}
          </Flex>
        </Flex>
        {pinnedSketches && pinnedSketches.length > 0 ? (
          <PinnedItemsSample pinnedSketches={pinnedSketches} />
        ) : (
          <Box h={rem(16)} />
        )}
        <ItemsTable
          items={getCollectionSampleItems(itemSketches)}
          collection={collection}
          sortingOptions={{ sort_column: "name", sort_direction: "asc" }}
          visibleColumnsMap={SAMPLE_VISIBLE_COLUMNS_MAP}
          // The page lets people select the items of a collection they can
          // write to, which adds a column
          onToggleSelected={_.noop}
        />
      </Box>
    </Box>
  );
};

type CollectionCaptionSampleProps = {
  headerSketch: CollectionHeaderSketch | undefined;
};

/**
 * The collection's name and description. The name is plain text rather than
 * the real `EditableText`, whose text sits in a textarea, which a skeleton
 * draws as one block.
 */
const CollectionCaptionSample = ({
  headerSketch,
}: CollectionCaptionSampleProps) => {
  const hasRoomForDescription =
    headerSketch != null &&
    headerSketch.isEditable &&
    !headerSketch.description;

  return (
    <Box>
      <Flex align="center" gap="sm">
        <Icon name="folder" size={24} />
        <Box
          component="h1"
          m={0}
          p="calc(0.25rem + 1px)"
          fz={rem(28)}
          fw={900}
          lh={1.57}
        >
          {headerSketch?.name ?? SAMPLE_COLLECTION.name}
        </Box>
      </Flex>
      {headerSketch?.description && (
        <Text p="calc(0.25rem + 1px)" lh={1.57} maw={rem(400)}>
          {headerSketch.description}
        </Text>
      )}
      {hasRoomForDescription && (
        // The unseen "Add description" an editable collection keeps room for
        <Box {...SKELETON_HINTS.ignore}>
          <EditableDescription
            description={null}
            placeholder={t`Add description`}
            canWrite={false}
            maw={rem(400)}
            onChange={_.noop}
          />
        </Box>
      )}
    </Box>
  );
};
