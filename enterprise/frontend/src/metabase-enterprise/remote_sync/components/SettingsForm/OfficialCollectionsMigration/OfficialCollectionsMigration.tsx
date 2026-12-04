import { useLocalStorage } from "@mantine/hooks";
import cx from "classnames";
import { useEffect, useMemo, useState } from "react";
import { t } from "ttag";

import {
  useListCollectionItemsQuery,
  useListCollectionsTreeQuery,
} from "metabase/api";
import { useGetIcon } from "metabase/hooks/use-icon";
import { CollapsibleSettingsSection } from "metabase/settings-components";
import {
  Box,
  Button,
  Group,
  Icon,
  Loader,
  Stack,
  Text,
  UnstyledButton,
} from "metabase/ui";
import type { Collection, CollectionId } from "metabase-types/api";

import S from "./OfficialCollectionsMigration.module.css";

// PROTOTYPE: mocked. How long the fake migration takes.
const FAKE_MIGRATION_DURATION_MS = 2500;

// PROTOTYPE: mocked. Remembers the fake migration across reloads, so the
// section can open by default only while there's something to migrate.
const MIGRATED_KEY = "prototype-official-collections-migrated";

type OfficialCollection = {
  id: CollectionId;
  name: string;
  /** Unofficial ancestors' names, outermost first; empty at the root. */
  parentNames: string[];
};

const COLLECTIONS_TREE_QUERY = {
  "exclude-other-user-collections": true,
  "exclude-archived": true,
} as const;

// Nested rows step in by the width of the chevron and its gap.
const INDENT_PER_DEPTH = 18;

const getRowIndent = (depth: number) =>
  `calc(var(--mantine-spacing-xs) + ${depth * INDENT_PER_DEPTH}px)`;

/**
 * The outermost official collections: each official collection whose
 * ancestors are all unofficial. Official collections inside them move along
 * with their parent, so they aren't listed separately.
 */
function findOutermostOfficialCollections(
  collections: Collection[],
  parentNames: string[] = [],
): OfficialCollection[] {
  return collections.flatMap((collection) =>
    collection.authority_level === "official"
      ? [{ id: collection.id, name: collection.name, parentNames }]
      : findOutermostOfficialCollections(collection.children ?? [], [
          ...parentNames,
          collection.name,
        ]),
  );
}

/**
 * PROTOTYPE: Git integration replaces Official collections. When the instance
 * still has some, this explains what happens to them and shows what moving
 * them into the synced repository would include.
 */
export function OfficialCollectionsMigration() {
  const { data: collections = [] } = useListCollectionsTreeQuery(
    COLLECTIONS_TREE_QUERY,
  );
  const officialCollections = useMemo(
    () => findOutermostOfficialCollections(collections),
    [collections],
  );

  // PROTOTYPE: mocked. Nothing moves; the migration only pretends to run.
  const [isMigrated, setIsMigrated] = useLocalStorage({
    key: MIGRATED_KEY,
    defaultValue: false,
    getInitialValueInEffect: false,
  });
  const [isMigrating, setIsMigrating] = useState(false);

  useEffect(() => {
    if (!isMigrating) {
      return;
    }
    const timeout = setTimeout(() => {
      setIsMigrated(true);
      setIsMigrating(false);
    }, FAKE_MIGRATION_DURATION_MS);
    return () => clearTimeout(timeout);
  }, [isMigrating, setIsMigrated]);

  // No legacy Official collections: nothing to migrate or report.
  if (officialCollections.length === 0) {
    return null;
  }

  return (
    <CollapsibleSettingsSection
      title={t`Migrate your old Official collections to git`}
      // Open while there's something to migrate; once migrated, closed.
      // Only read on mount, which waits for the collections to load.
      defaultOpened={!isMigrated}
    >
      <Stack gap="md">
        <Text>
          {t`Git integration replaces the old Official Collections feature. Synced content is what's official now. When git integration is enabled, the old feature is hidden, including badges.`}
        </Text>
        {!isMigrated && (
          <Text>
            {t`If you'd like, we can automatically put all your old Official collections into your git repository. Any collection that was marked as official will have all of its contents and sub-collections put in git. Here's exactly what will be moved.`}
          </Text>
        )}
        {isMigrated ? (
          <Stack className={S.treeCard} gap="lg">
            <Stack align="center" gap="sm" pt="lg" ta="center">
              <Icon name="check_filled" size={32} c="core-green-saturated" />
              <Text fw={700}>{t`All your old Official content is in git`}</Text>
              <Text c="text-secondary" maw="32rem">
                {t`Every collection that was marked as official, with all of its contents and sub-collections, has been migrated to your synced repository.`}
              </Text>
            </Stack>
            <Group>
              {/* PROTOTYPE: debug control to replay the migration. */}
              <Button
                variant="subtle"
                size="compact-sm"
                c="text-secondary"
                fw="normal"
                onClick={() => setIsMigrated(false)}
              >
                {t`(Reset this interaction)`}
              </Button>
            </Group>
          </Stack>
        ) : (
          <>
            <Box
              component="ul"
              role="tree"
              aria-label={t`Official collections to move to git`}
              className={S.treeCard}
            >
              {officialCollections.map((collection) => (
                <CollectionNode
                  key={collection.id}
                  id={collection.id}
                  name={collection.name}
                  parentNames={collection.parentNames}
                  isOfficial
                  depth={0}
                />
              ))}
            </Box>
            <Group justify="flex-end">
              <Button
                variant="filled"
                loading={isMigrating}
                onClick={() => setIsMigrating(true)}
              >
                {t`Migrate`}
              </Button>
            </Group>
          </>
        )}
      </Stack>
    </CollapsibleSettingsSection>
  );
}

function CollectionNode({
  id,
  name,
  parentNames = [],
  isOfficial = false,
  depth,
}: {
  id: CollectionId;
  name: string;
  parentNames?: string[];
  isOfficial?: boolean;
  depth: number;
}) {
  const [isExpanded, setIsExpanded] = useState(false);

  return (
    <Box component="li" role="treeitem" aria-expanded={isExpanded}>
      <UnstyledButton
        className={S.row}
        pl={getRowIndent(depth)}
        onClick={() => setIsExpanded((expanded) => !expanded)}
      >
        <Icon
          name="chevronright"
          size={12}
          className={cx(S.chevron, { [S.chevronExpanded]: isExpanded })}
        />
        {isOfficial ? (
          // The old Official badge, as these collections had before.
          <Icon
            name="official_collection"
            c="core-yellow-saturated"
            className={S.badgeIcon}
          />
        ) : (
          <Icon name="folder" className={S.icon} />
        )}
        <Text truncate>{name}</Text>
        {parentNames.length > 0 && (
          <Text c="text-secondary" size="sm" truncate>
            {t`in ${parentNames.join(" / ")}`}
          </Text>
        )}
      </UnstyledButton>
      {isExpanded && <CollectionContents id={id} depth={depth + 1} />}
    </Box>
  );
}

function CollectionContents({
  id,
  depth,
}: {
  id: CollectionId;
  depth: number;
}) {
  const getIcon = useGetIcon();
  const { data, isLoading } = useListCollectionItemsQuery({ id });
  const items = useMemo(
    () =>
      [...(data?.data ?? [])].sort(
        (a, b) =>
          Number(b.model === "collection") - Number(a.model === "collection") ||
          a.name.localeCompare(b.name),
      ),
    [data],
  );

  if (isLoading) {
    return (
      <Box className={S.row} pl={getRowIndent(depth)}>
        <span className={S.chevronSpacer} />
        <Loader size="xs" />
      </Box>
    );
  }

  if (items.length === 0) {
    return (
      <Box className={S.row} pl={getRowIndent(depth)}>
        <span className={S.chevronSpacer} />
        <Text c="text-secondary">{t`Empty`}</Text>
      </Box>
    );
  }

  return (
    <Box component="ul" role="group" className={S.group}>
      {items.map((item) =>
        item.model === "collection" ? (
          <CollectionNode
            key={`collection-${item.id}`}
            id={item.id}
            name={item.name}
            isOfficial={item.authority_level === "official"}
            depth={depth}
          />
        ) : (
          <Box
            key={`${item.model}-${item.id}`}
            component="li"
            role="treeitem"
            className={S.row}
            pl={getRowIndent(depth)}
          >
            <span className={S.chevronSpacer} />
            <Icon {...getIcon(item)} className={S.icon} />
            <Text truncate>{item.name}</Text>
          </Box>
        ),
      )}
    </Box>
  );
}
