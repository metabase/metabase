import { Group, Paper, Skeleton, Stack } from "metabase/ui";

const LINE_WIDTHS = ["35%", "50%", "42%", "28%", "60%", "38%", "46%", "30%"];

export function YamlDiffSkeleton() {
  return (
    <Paper
      withBorder
      radius="sm"
      shadow="none"
      data-testid="yaml-diff-skeleton"
    >
      <Group px="md" py="sm">
        <Skeleton h="2rem" w="40%" />
      </Group>
      <Stack gap="sm" p="md">
        {LINE_WIDTHS.map((width) => (
          <Skeleton key={width} h="0.75rem" w={width} />
        ))}
      </Stack>
    </Paper>
  );
}
