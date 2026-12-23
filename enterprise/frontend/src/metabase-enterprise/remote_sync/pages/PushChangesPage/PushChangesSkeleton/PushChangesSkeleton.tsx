import { Box, Group, Skeleton, Stack } from "metabase/ui";

import { YamlDiffSkeleton } from "../ChangeDetails/YamlDiffSkeleton";
import S from "../PushChangesPage.module.css";

const TREE_ROWS = [
  { width: "45%", depth: 0 },
  { width: "60%", depth: 1 },
  { width: "70%", depth: 1 },
  { width: "35%", depth: 0 },
  { width: "55%", depth: 1 },
];

/** The layout of the page, shown while the changes to push are loading. */
export function PushChangesSkeleton() {
  return (
    <>
      <Box className={S.review} aria-busy data-testid="push-changes-skeleton">
        <Box className={S.treePane} p="md">
          <Skeleton h="2rem" mb="lg" style={{ flexShrink: 0 }} />
          <Stack gap="md" px="sm">
            {TREE_ROWS.map(({ width, depth }) => (
              <Group key={width} gap="sm" wrap="nowrap" pl={`${depth}rem`}>
                <Skeleton h="1rem" w="1rem" style={{ flexShrink: 0 }} />
                <Skeleton h="1rem" w={width} />
              </Group>
            ))}
          </Stack>
        </Box>
        <Box className={S.detailsPane} p="lg" pt="md">
          <Stack gap="lg">
            <Skeleton h="1.5rem" w="16rem" />
            <Stack gap="sm" mb="md">
              <Skeleton h="0.75rem" w="6rem" />
              <Skeleton h="1rem" w="50%" />
            </Stack>
            <YamlDiffSkeleton />
          </Stack>
        </Box>
      </Box>
      <Group px="lg" py="md" gap="sm" align="flex-end" wrap="nowrap">
        <Stack gap="xs" flex={1}>
          <Skeleton h="0.75rem" w="7rem" />
          <Skeleton h="2.5rem" />
        </Stack>
        <Skeleton h="2.5rem" w="5rem" />
        <Skeleton h="2.5rem" w="9rem" />
      </Group>
    </>
  );
}
