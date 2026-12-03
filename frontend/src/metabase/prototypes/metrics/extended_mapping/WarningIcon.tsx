import { Box, Group, HoverCard, Icon, Stack, Text } from "metabase/ui";

import type { MatchWarning } from "./grain";

/** A sign on a match, amber for a warning and grey for a hint; hover it for the details, in a card. */
export function WarningIcon({
  warnings,
  size,
}: {
  warnings: MatchWarning[];
  size?: number;
}) {
  if (warnings.length === 0) {
    return null;
  }
  const isWarning = warnings.some(({ level }) => level === "warning");
  return (
    <HoverCard position="top" shadow="md" openDelay={150}>
      <HoverCard.Target>
        <Box component="span" display="inline-flex" flex="none">
          <Icon
            name={isWarning ? "warning" : "info"}
            size={size}
            c={isWarning ? "feedback-warning" : "text-secondary"}
          />
        </Box>
      </HoverCard.Target>
      <HoverCard.Dropdown>
        <Stack gap="md" p="md" w={280}>
          {warnings.map(({ title, sides, note, source }) => (
            <Stack key={title} gap="xs">
              <Text fw="bold">{title}</Text>
              <Box>
                {sides.map(({ name, detail }) => (
                  <Group
                    key={`${name}/${detail}`}
                    gap="md"
                    wrap="nowrap"
                    justify="space-between"
                    align="flex-start"
                  >
                    <Text size="sm" flex="none">
                      {name}
                    </Text>
                    <Text size="sm" c="text-secondary" ta="right">
                      {detail}
                    </Text>
                  </Group>
                ))}
              </Box>
              <Text size="sm">{note}</Text>
              {source && (
                <Text size="xs" c="text-secondary">
                  {`Matched in ${source}`}
                </Text>
              )}
            </Stack>
          ))}
        </Stack>
      </HoverCard.Dropdown>
    </HoverCard>
  );
}
