import cx from "classnames";
import { useState } from "react";

import {
  ActionIcon,
  Box,
  Flex,
  Group,
  Icon,
  Stack,
  Text,
  TextInput,
  Title,
  Tooltip,
} from "metabase/ui";

import RowS from "../explorer_v2/DimensionsPanel.module.css";
import { KIND_ICONS } from "../extended_mapping/KindIcon";
import { MappingCanvas } from "../extended_mapping/MappingCanvas";
import {
  EMPTY_MATCHING,
  matchDimensions,
  removeMatch,
  renameMatch,
} from "../extended_mapping/matching";
import { ambiguousNamesOf, describeMatch } from "../extended_mapping/origin";

import type { SideBySideExample } from "./data";

/** V3 columns stitching's canvas, without the definition and the preview: match, then name. */
export function V3SideBySide({ example }: { example: SideBySideExample }) {
  const [matching, setMatching] = useState(EMPTY_MATCHING);
  const [editing, setEditing] = useState<string | null>(null);
  const components = example.terms;
  const ambiguous = ambiguousNamesOf(components);
  const metricDimensions = matchDimensions(components, matching).matches.filter(
    (match) => match.isComplete,
  );

  return (
    <Flex flex="1 1 auto" mih={0} align="stretch">
      <Box flex="1 1 0" miw={0} h="100%" pt="lg">
        <MappingCanvas
          components={components}
          matching={matching}
          onChange={setMatching}
          iconOf={(component) =>
            components.find(({ id }) => id === component.id)?.type === "metric"
              ? "metric"
              : "ruler"
          }
        />
      </Box>
      <Stack
        flex="0 0 30%"
        maw={400}
        gap="xs"
        p="lg"
        style={{ borderLeft: "1px solid var(--mb-color-border-neutral)" }}
      >
        <Group gap="xs" mb="xs">
          <Title order={5}>Dimensions in this metric</Title>
          <Text c="text-secondary" size="sm">
            {metricDimensions.length}
          </Text>
        </Group>
        {metricDimensions.map((match) => {
          const { name, defaultName, owner } = describeMatch(match, ambiguous);
          return (
            <Group
              key={match.id}
              gap={0}
              wrap="nowrap"
              pr="xs"
              className={cx(RowS.row)}
            >
              <Group className={RowS.rowButton} pr="xs" gap="sm" wrap="nowrap">
                <Icon name={KIND_ICONS[match.kind]} className={RowS.rowIcon} />
                {editing === match.key ? (
                  <TextInput
                    flex={1}
                    size="sm"
                    aria-label="Dimension name"
                    placeholder={defaultName}
                    defaultValue={name}
                    autoFocus
                    onFocus={(event) => event.currentTarget.select()}
                    onBlur={(event) => {
                      setEditing(null);
                      setMatching(
                        renameMatch(matching, match, event.currentTarget.value),
                      );
                    }}
                    onKeyDown={(event) => {
                      if (event.key === "Enter") {
                        event.currentTarget.blur();
                      }
                      if (event.key === "Escape") {
                        setEditing(null);
                      }
                    }}
                  />
                ) : (
                  <>
                    <Text truncate className={RowS.rowName}>
                      {name}
                    </Text>
                    {owner && (
                      <Text size="sm" c="text-secondary" flex="none">
                        {owner}
                      </Text>
                    )}
                  </>
                )}
              </Group>
              <Tooltip label="Rename">
                <ActionIcon
                  variant="subtle"
                  c="text-secondary"
                  size="sm"
                  aria-label={`Rename ${name}`}
                  onClick={() => setEditing(match.key)}
                >
                  <Icon name="pencil" size={14} />
                </ActionIcon>
              </Tooltip>
              <ActionIcon
                variant="subtle"
                c="text-secondary"
                size="sm"
                aria-label={`Disconnect ${name}`}
                onClick={() => setMatching(removeMatch(matching, match))}
              >
                <Icon name="close" size={14} />
              </ActionIcon>
            </Group>
          );
        })}
        {metricDimensions.length === 0 && (
          <Text size="sm" c="text-secondary">
            Connect a dimension across all components to add it to the metric.
          </Text>
        )}
      </Stack>
    </Flex>
  );
}
