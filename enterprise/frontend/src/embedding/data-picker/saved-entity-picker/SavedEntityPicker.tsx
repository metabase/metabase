import { useCallback, useMemo, useState } from "react";

import {
  useGetCollectionQuery,
  useListCollectionsTreeQuery,
} from "metabase/api";
import { PERSONAL_COLLECTIONS } from "metabase/common/collections/constants";
import type { CollectionTreeItem } from "metabase/common/collections/utils";
import {
  buildCollectionTree,
  currentUserPersonalCollections,
  isRootPersonalCollection,
  nonPersonalOrArchivedCollection,
} from "metabase/common/collections/utils";
import { DelayedLoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper/DelayedLoadingAndErrorWrapper";
import { Tree } from "metabase/common/components/tree";
import type { ITreeNodeItem } from "metabase/common/components/tree/types";
import CS from "metabase/css/core/index.css";
import { getUser } from "metabase/current-user";
import type { DataSource } from "metabase/embedding-sdk/types/components/data-picker";
import { useSelector } from "metabase/redux";
import {
  getIsRemoteSyncEnabled,
  getIsRemoteSyncMarkOfficial,
} from "metabase/settings";
import { Box, Icon, UnstyledButton } from "metabase/ui";
import { mergeLazily } from "metabase/utils/merge-lazily";
import type {
  Collection,
  CollectionId,
  DatabaseId,
  User,
} from "metabase-types/api";

import type { SavedEntityType } from "../types";

import { SavedEntityList } from "./SavedEntityList";
import SavedEntityPickerS from "./SavedEntityPicker.module.css";
import { CARD_INFO, COLLECTION_TREE_REQUEST } from "./constants";
import { findCollectionById } from "./utils";

interface SavedEntityPickerProps {
  type: SavedEntityType;
  /** Lists only these Library collections and their subcollections. */
  libraryCollections?: Collection[];
  collectionId?: CollectionId | null;
  selectedSource?: DataSource;
  databaseId?: DatabaseId | null;
  onSelect: (source: DataSource) => void;
  /** Without it, the title shows without a back link. */
  onBack?: () => void;
}

const getOurAnalyticsCollection = (
  collectionEntity: Collection,
): CollectionTreeItem => ({
  ...collectionEntity,
  // "Our analytics" is shown here as a flat clickable target; its real children
  // are already listed by buildCollectionTree below, so we explicitly empty
  // them to avoid duplicating the tree.
  children: [],
  schemaName: "Everything else",
  icon: "folder",
});

// A sentinel root node that buildCollectionTree special-cases by id; it isn't a
// real Collection, so we assert the type here rather than fabricate every field.
const ALL_PERSONAL_COLLECTIONS_ROOT = mergeLazily(
  PERSONAL_COLLECTIONS,
) as Collection;

export function SavedEntityPicker(props: SavedEntityPickerProps) {
  const { data: collections, error: collectionsError } =
    useListCollectionsTreeQuery(COLLECTION_TREE_REQUEST);
  const { data: rootCollection, isLoading: isRootCollectionLoading } =
    useGetCollectionQuery({ id: "root" });
  const currentUser = useSelector(getUser);

  // The starting collection is picked once, so wait for "Our analytics" to load
  // or fail: users without access to it still get the picker.
  if (!collections || isRootCollectionLoading || !currentUser) {
    return <DelayedLoadingAndErrorWrapper loading error={collectionsError} />;
  }

  return (
    <InnerSavedEntityPicker
      {...props}
      collections={collections}
      rootCollection={rootCollection}
      currentUser={currentUser}
    />
  );
}

interface InnerSavedEntityPickerProps extends SavedEntityPickerProps {
  collections: Collection[];
  rootCollection?: Collection;
  currentUser: User;
}

function InnerSavedEntityPicker({
  collectionId,
  type,
  selectedSource,
  databaseId,
  onSelect,
  onBack,
  libraryCollections,
  collections,
  rootCollection,
  currentUser,
}: InnerSavedEntityPickerProps) {
  const isRemoteSyncEnabled = useSelector(getIsRemoteSyncEnabled);
  const isRemoteSyncMarkOfficial = useSelector(getIsRemoteSyncMarkOfficial);
  const collectionTree = useMemo<CollectionTreeItem[]>(() => {
    const modelFilter = (model: string) => CARD_INFO[type].model === model;

    if (libraryCollections) {
      return buildCollectionTree(libraryCollections, {
        modelFilter,
        isRemoteSyncEnabled,
        isRemoteSyncMarkOfficial,
      });
    }

    const preparedCollections: Collection[] = [];
    const userPersonalCollections = currentUserPersonalCollections(
      collections,
      currentUser.id,
    );
    const nonPersonalOrArchivedCollections = collections.filter(
      nonPersonalOrArchivedCollection,
    );

    preparedCollections.push(...userPersonalCollections);
    preparedCollections.push(...nonPersonalOrArchivedCollections);

    if (currentUser.is_superuser) {
      const otherPersonalCollections = collections.filter(
        (collection) =>
          isRootPersonalCollection(collection) &&
          collection.personal_owner_id !== currentUser.id,
      );

      if (otherPersonalCollections.length > 0) {
        preparedCollections.push({
          ...ALL_PERSONAL_COLLECTIONS_ROOT,
          children: otherPersonalCollections,
        });
      }
    }

    return [
      ...(rootCollection ? [getOurAnalyticsCollection(rootCollection)] : []),
      ...resolveLibraryNodes(
        buildCollectionTree(preparedCollections, {
          modelFilter,
          isRemoteSyncEnabled,
          isRemoteSyncMarkOfficial,
        }),
      ),
    ];
  }, [
    collections,
    rootCollection,
    currentUser,
    type,
    libraryCollections,
    isRemoteSyncEnabled,
    isRemoteSyncMarkOfficial,
  ]);

  const [selectedCollectionId, setSelectedCollectionId] = useState<
    CollectionId | undefined
  >(() => {
    if (collectionId != null) {
      const collection = findCollectionById(collectionTree, collectionId);
      if (collection) {
        return collection.id;
      }
    }
    return collectionTree[0]?.id;
  });

  const handleSelect = useCallback((collection: ITreeNodeItem) => {
    if (collection.id === PERSONAL_COLLECTIONS.id) {
      return;
    }
    // Tree erases node ids to string | number, but a selected collection
    // node's id is always a CollectionId.
    setSelectedCollectionId(collection.id);
  }, []);

  return (
    <Box className={SavedEntityPickerS.SavedEntityPickerRoot}>
      <Box className={SavedEntityPickerS.CollectionsContainer}>
        {onBack ? (
          <UnstyledButton
            className={SavedEntityPickerS.BackButton}
            onClick={onBack}
            data-testid="saved-entity-back-navigation"
          >
            <Icon name="chevronleft" className={CS.mr1} aria-hidden />
            {CARD_INFO[type].title}
          </UnstyledButton>
        ) : (
          <Box
            className={SavedEntityPickerS.Title}
            data-testid="saved-entity-title"
          >
            {CARD_INFO[type].title}
          </Box>
        )}
        <Box m="0.5rem 0" data-testid="saved-entity-collection-tree">
          <Tree
            data={collectionTree}
            onSelect={handleSelect}
            selectedId={selectedCollectionId}
          />
        </Box>
      </Box>
      <SavedEntityList
        type={type}
        collectionId={selectedCollectionId}
        selectedSource={selectedSource}
        databaseId={databaseId}
        onSelect={onSelect}
      />
    </Box>
  );
}

// The Library only holds its Data and Metrics collections, so when a
// single collection is left after filtering, the Library node stands for it:
// selecting the Library lists that collection's items instead of nothing. Same rule
// as `useGetResolvedLibraryCollection` in the core pickers.
function resolveLibraryNodes(
  collectionTree: CollectionTreeItem[],
): CollectionTreeItem[] {
  return collectionTree.map((collection) =>
    collection.type === "library" && collection.children.length === 1
      ? {
          ...collection.children[0],
          name: collection.name,
          schemaName: collection.schemaName,
          icon: collection.icon,
        }
      : collection,
  );
}
