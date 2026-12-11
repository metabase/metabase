import { useLocation } from "metabase/router";
import { Anchor, Box, HoverCard, Icon, Stack, Text } from "metabase/ui";
import type { IconName } from "metabase-types/api";

import type { Kind } from "../explorer_v3/catalog";
import type { Dimension } from "../explorer_v3/dimensions";

import { sampleOf } from "./catalog";
import { definitionHrefOf } from "./saved";

export const KIND_ICONS: Record<Kind, IconName> = {
  string: "string",
  number: "int",
  boolean: "io",
  date: "calendar",
  country: "location",
  state: "location",
};

/** One term's side of a dimension. */
type Side = { termId: string; term: string; dimension: Dimension };

/** One line per column it reads. */
const columnsOf = ({ columns }: Dimension) => [
  ...new Set(
    columns.map(
      (column) => `${column.column} in ${column.field.split(".")[0]}`,
    ),
  ),
];

/**
 * The dimension's type. On hover, a card with what it reads and a few of its
 * values. A dimension of a metric over several tables is that metric's own:
 * the card names the metric and links to its definition, not its columns.
 */
export function KindIcon({
  sides,
  showsTerm = false,
  size,
  secondary = false,
}: {
  sides: Side[];
  /** Says which term each line is about: for a row that stands for several. */
  showsTerm?: boolean;
  size?: number;
  secondary?: boolean;
}) {
  const { pathname } = useLocation();
  const [first] = sides;
  if (!first) {
    return null;
  }
  const samples = [
    ...new Set(sides.flatMap(({ dimension }) => sampleOf(dimension) ?? [])),
  ];
  return (
    <HoverCard position="left" shadow="md" openDelay={150}>
      <HoverCard.Target>
        <Box component="span" display="inline-flex" flex="none">
          <Icon
            name={KIND_ICONS[first.dimension.kind]}
            size={size}
            c={secondary ? "text-secondary" : undefined}
          />
        </Box>
      </HoverCard.Target>
      <HoverCard.Dropdown>
        <Stack gap="sm" p="md" maw={320}>
          <Box>
            <Text size="xs" c="text-secondary">
              Reads
            </Text>
            {sides.map(({ termId, term, dimension }) => {
              const href = definitionHrefOf(pathname, termId);
              return dimension.columns.length > 1 ? (
                <Text key={termId} size="sm">
                  {"Dimension of "}
                  {href ? (
                    <Anchor href={href} target="_blank" size="sm">
                      {term}
                    </Anchor>
                  ) : (
                    term
                  )}
                </Text>
              ) : (
                columnsOf(dimension).map((column) => (
                  <Text key={`${termId}/${column}`} size="sm">
                    {showsTerm ? `${term}: ${column}` : column}
                  </Text>
                ))
              );
            })}
          </Box>
          {samples.length > 0 && (
            <Box>
              <Text size="xs" c="text-secondary">
                Examples
              </Text>
              {samples.map((sample) => (
                <Text key={sample} size="sm">
                  {sample}
                </Text>
              ))}
            </Box>
          )}
        </Stack>
      </HoverCard.Dropdown>
    </HoverCard>
  );
}
