import { useClipboard, useDisclosure } from "@mantine/hooks";
import cx from "classnames";
import { useMemo } from "react";
import { t } from "ttag";

import { useListCollectionsTreeQuery } from "metabase/api";
import { CollapsibleSettingsSection } from "metabase/settings-components";
import { Box, Button, Group, Icon, Stack, Text } from "metabase/ui";
import type { Collection } from "metabase-types/api";

import S from "./OfficialCollectionsMigration.module.css";

type OfficialCollection = {
  id: Collection["id"];
  name: string;
  /** Where it sits, e.g. "Our analytics / Sales". */
  path: string;
};

// The same tree the nav uses; official collections can sit at any depth.
const COLLECTIONS_TREE_QUERY = {
  "exclude-other-user-collections": true,
  "exclude-archived": true,
} as const;

function findOfficialCollections(
  collections: Collection[],
  parentPath: string[] = [],
): OfficialCollection[] {
  return collections.flatMap((collection) => {
    const path = [...parentPath, collection.name];
    const own: OfficialCollection[] =
      collection.authority_level === "official"
        ? [
            {
              id: collection.id,
              name: collection.name,
              path: ["Our analytics", ...parentPath].join(" / "),
            },
          ]
        : [];
    return [
      ...own,
      ...findOfficialCollections(collection.children ?? [], path),
    ];
  });
}

/**
 * The instructions for an AI agent, following the Remote sync and
 * agent-driven development docs: work in a Read-write Metabase on a branch,
 * use the Metabase CLI, make synced collections self-contained, sync
 * top-level collections, put table-based metrics in the Library, and hand
 * off a pull request for review.
 */
function getMigrationPrompt(
  instanceUrl: string,
  officialCollections: OfficialCollection[],
): string {
  const collectionList = officialCollections
    .map(({ id, name, path }) => `- "${name}" (ID ${id}), in ${path}`)
    .join("\n");

  // eslint-disable-next-line metabase/no-literal-metabase-strings -- instructions for an AI agent, naming the Metabase product and CLI it works with; admin-only
  return `Migrate this Metabase's Official collections into Git with Remote sync.

Official collections are a legacy feature. With Remote sync (git integration) on, content synced from the repository is what counts as official, so Metabase hides the old Official collections feature. Move the content of these collections into synced collections so it stays official and versioned:

Metabase: ${instanceUrl}
Official collections:
${collectionList}

## Before you start

- Use the Metabase CLI (\`mb\`) with the metabase-cli agent skill (https://github.com/metabase/agent-skills/tree/main/skills/metabase-cli). Log in as an admin: \`mb auth login --url ${instanceUrl}\`.
- Work in a Metabase connected to the repository in Read-write mode, ideally a development Metabase. Production should stay in Read-only mode and only pull changes.
- Create a new branch for this work (Admin > Settings > Remote sync > Sync branch), for example \`migrate-official-collections\`, so the change goes through a pull request.

## Steps

1. Inventory. For each official collection above, list everything in it, including sub-collections: questions, models, metrics, dashboards, documents, timelines, and events. For each item, note anything it depends on outside the collection: questions or models it's built on, questions on its dashboards, dashboard filters that take values from other questions, click behaviors that link to other items, and @ mentions in documents.

2. Decide where each item goes.
   - Metrics built directly on tables: move them into the Library, and publish the tables they use to the Library. Metrics built on saved questions or models can't go in the Library; leave them in their collection.
   - Questions, models, dashboards, and documents: keep them in their collection, which you'll sync. The Library can't hold them.

3. Make each official collection syncable. Only top-level collections (directly in Our analytics) can be synced.
   - If an official collection is already top-level, leave it where it is.
   - If it's nested in a collection that isn't official, move it to the top level, or into another collection you're syncing.

4. Make the synced content self-contained. Everything an item needs must be in a synced collection or the Library, including every dependency you noted in step 1. Move dependencies into the official collection, or sync the collection they're in. Personal collections never sync, so move anything official content needs out of them.

5. Turn on sync. In Admin > Settings > Remote sync, under Collections to sync, turn on Sync for each top-level collection that holds official content, then save. If Metabase lists missing dependencies, resolve them (step 4) instead of skipping them.

6. Push and hand off. Push your changes to the branch with a message like "Migrate Official collections to Remote sync", open a pull request, and stop. A person should review the YAML diff before it's merged; production pulls it in once it is.

## Rules

- Move items; don't recreate or duplicate them. Recreated items lose their links, bookmarks, alerts, and subscriptions.
- Don't delete or archive anything, and don't move content out of collections that are already synced: removing content from a synced collection removes it from production on the next pull.
- Don't change permissions, alerts, or subscriptions. They don't sync, so each Metabase keeps its own.
- Synced content refers to databases by display name. Check that the production Metabase's databases have the same names as this one's.
- Table metadata doesn't sync; leave it alone.

## When you're done

Report what you moved (from and to), which collections now sync, anything you couldn't migrate and why, and the pull request link.`;
}

/**
 * PROTOTYPE: Git integration replaces Official collections. When the instance
 * still has some, this explains what happens to them and offers a prompt for
 * an AI agent to move their content into the synced repository.
 */
export function OfficialCollectionsMigration() {
  const { data: collections = [] } = useListCollectionsTreeQuery(
    COLLECTIONS_TREE_QUERY,
  );
  const officialCollections = useMemo(
    () => findOfficialCollections(collections),
    [collections],
  );
  const prompt = useMemo(
    () => getMigrationPrompt(window.location.origin, officialCollections),
    [officialCollections],
  );
  const clipboard = useClipboard({ timeout: 2000 });
  const [isPromptExpanded, { toggle: togglePrompt }] = useDisclosure(false);

  if (officialCollections.length === 0) {
    return null;
  }

  return (
    <CollapsibleSettingsSection
      title={t`Migrate your Official collections`}
      description={t`Use your AI agent to bring old Official collections to your git repo.`}
    >
      <Stack gap="md">
        <Text>
          {t`Git integration replaces the old Official Collections feature. Synced content is what's official now. When git integration is enabled, the old feature is hidden, including badges.`}
        </Text>
        <Text>
          {/* eslint-disable-next-line metabase/no-literal-metabase-strings -- names the Metabase CLI tool; admin-only */}
          {t`Your AI agent can help you put your old official collections in your synced repository via the Metabase CLI. Copy this prompt and give it to your agent.`}
        </Text>
        <Box className={S.promptBox}>
          <Group
            justify="space-between"
            px="md"
            pt="sm"
            style={{ borderBottom: "1px solid var(--mb-color-border-neutral)" }}
            pb="sm"
          >
            <Text fw={700} size="sm">{t`Prompt`}</Text>
            <Button
              size="compact-sm"
              variant="subtle"
              leftSection={<Icon name={clipboard.copied ? "check" : "copy"} />}
              onClick={() => clipboard.copy(prompt)}
            >
              {clipboard.copied ? t`Copied` : t`Copy`}
            </Button>
          </Group>
          <Box
            component="pre"
            className={cx(S.prompt, { [S.collapsed]: !isPromptExpanded })}
          >
            {prompt}
          </Box>
        </Box>
        <Box>
          <Button variant="subtle" size="compact-sm" onClick={togglePrompt}>
            {isPromptExpanded ? t`Show less` : t`Show the full prompt`}
          </Button>
        </Box>
      </Stack>
    </CollapsibleSettingsSection>
  );
}
