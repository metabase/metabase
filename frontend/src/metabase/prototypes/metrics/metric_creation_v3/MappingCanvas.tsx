import { useState } from "react";

import {
  Badge,
  Box,
  Button,
  Group,
  Icon,
  Stack,
  Text,
  Title,
} from "metabase/ui";

import type { Dimension } from "../explorer_v3/dimensions";

import S from "./MappingCanvas.module.css";
import {
  type Component,
  type Matching,
  addMatch,
  matchDimensions,
  matchOf,
  removeMatch,
} from "./matching";

const COLUMN_WIDTH = 260;
const COLUMN_GAP = 160;
const HEADER_HEIGHT = 80;
const ROW_HEIGHT = 48;
type Endpoint = { componentId: string; dimension: Dimension };

export function MappingCanvas({
  components,
  matching,
  onChange,
}: {
  components: Component[];
  matching: Matching;
  onChange: (matching: Matching) => void;
}) {
  const [selected, setSelected] = useState<Endpoint | null>(null);
  const [hoveredMatch, setHoveredMatch] = useState<string | null>(null);
  const { matches } = matchDimensions(components, matching);
  const complete = matches.filter((match) => match.isComplete);
  const width =
    Math.max(1, components.length) * (COLUMN_WIDTH + COLUMN_GAP) - COLUMN_GAP;
  const height =
    HEADER_HEIGHT +
    Math.max(1, ...components.map((component) => component.dimensions.length)) *
      ROW_HEIGHT;
  const selectedMatch = selected
    ? matchOf(matches, selected.componentId, selected.dimension.id)
    : undefined;
  const canConnect = (endpoint: Endpoint) =>
    selected !== null &&
    endpoint.componentId !== selected.componentId &&
    endpoint.dimension.kind === selected.dimension.kind &&
    !matchOf(matches, endpoint.componentId, endpoint.dimension.id) &&
    !selectedMatch?.members[endpoint.componentId];
  const handleConnect = (endpoint: Endpoint) => {
    if (!selected || !canConnect(endpoint)) {
      setSelected(endpoint);
      return;
    }
    onChange(
      addMatch(
        matching,
        selectedMatch,
        {
          componentId: selected.componentId,
          dimensionId: selected.dimension.id,
        },
        {
          componentId: endpoint.componentId,
          dimensionId: endpoint.dimension.id,
        },
      ),
    );
    setSelected(null);
  };

  return (
    <Stack p="xl" gap="lg" h="100%">
      <Group justify="space-between" align="flex-start">
        <Stack gap="xs">
          <Title order={3}>Map dimensions across components</Title>
          <Text c="text-secondary">
            Connect dimensions that mean the same thing. A dimension needs a
            connection to every component.
          </Text>
        </Stack>
        <Badge variant="light">{`${complete.length} metric dimensions`}</Badge>
      </Group>
      <Group mih={32}>
        <Icon name="link" c="text-brand" />
        <Text role="status" c={selected ? "text-brand" : "text-secondary"}>
          {selected
            ? `Connecting ${selected.dimension.label} · choose a highlighted dimension in another column`
            : "Drag a dimension onto another, or click two dimensions to connect them."}
        </Text>
        {selected && (
          <Button size="sm" variant="subtle" onClick={() => setSelected(null)}>
            Cancel
          </Button>
        )}
      </Group>
      <Box className={S.viewport} flex={1}>
        <div className={S.canvas} style={{ width, minHeight: height }}>
          <svg
            className={S.lines}
            width={width}
            height={height}
            aria-hidden="true"
          >
            {matches.flatMap((match) => {
              const endpoints = components.flatMap((component, columnIndex) => {
                const member = match.members[component.id];
                const rowIndex = component.dimensions.findIndex(
                  (dimension) => dimension.id === member?.id,
                );
                return rowIndex < 0
                  ? []
                  : [
                      {
                        columnIndex,
                        y:
                          HEADER_HEIGHT +
                          rowIndex * ROW_HEIGHT +
                          ROW_HEIGHT / 2,
                      },
                    ];
              });
              return endpoints.slice(1).map((end, index) => {
                const start = endpoints[index];
                if (!start) {
                  return null;
                }
                const x1 =
                  start.columnIndex * (COLUMN_WIDTH + COLUMN_GAP) +
                  COLUMN_WIDTH;
                const x2 = end.columnIndex * (COLUMN_WIDTH + COLUMN_GAP);
                const highlighted =
                  hoveredMatch === match.id || selectedMatch?.id === match.id;
                return (
                  <path
                    key={`${match.id}:${index}`}
                    d={`M ${x1} ${start.y} C ${x1 + COLUMN_GAP / 2} ${start.y}, ${x2 - COLUMN_GAP / 2} ${end.y}, ${x2} ${end.y}`}
                    className={highlighted ? S.highlightedLine : S.line}
                  />
                );
              });
            })}
          </svg>
          {components.map((component) => (
            <div
              key={component.id}
              className={S.column}
              style={{ width: COLUMN_WIDTH }}
            >
              <div className={S.header}>
                <Group gap="sm">
                  <Icon name="metric" c="text-brand" />
                  <Title order={4}>{component.name}</Title>
                </Group>
                <Text
                  size="sm"
                  c="text-secondary"
                >{`${component.dimensions.length} dimensions`}</Text>
              </div>
              {component.dimensions.map((dimension) => {
                const endpoint = { componentId: component.id, dimension };
                const match = matchOf(matches, component.id, dimension.id);
                const isSelected =
                  selected?.componentId === component.id &&
                  selected.dimension.id === dimension.id;
                return (
                  <button
                    key={dimension.id}
                    type="button"
                    className={S.dimension}
                    data-selected={isSelected}
                    data-compatible={canConnect(endpoint)}
                    data-connected={Boolean(match)}
                    aria-pressed={isSelected}
                    aria-label={`${component.name}: ${dimension.label}${match ? ", connected" : ""}`}
                    draggable
                    onDragStart={(event) => {
                      setSelected(endpoint);
                      event.dataTransfer.setData("text/plain", dimension.id);
                      event.dataTransfer.effectAllowed = "link";
                    }}
                    onDragOver={(event) => {
                      if (canConnect(endpoint)) {
                        event.preventDefault();
                        event.dataTransfer.dropEffect = "link";
                      }
                    }}
                    onDrop={(event) => {
                      event.preventDefault();
                      if (canConnect(endpoint)) {
                        handleConnect(endpoint);
                      }
                    }}
                    onDragEnd={() => setSelected(null)}
                    onClick={() =>
                      isSelected ? setSelected(null) : handleConnect(endpoint)
                    }
                    onMouseEnter={() => setHoveredMatch(match?.id ?? null)}
                    onMouseLeave={() => setHoveredMatch(null)}
                  >
                    <Icon
                      name={dimension.kind === "date" ? "calendar" : "string"}
                      size={14}
                    />
                    <span>{dimension.label}</span>
                    <span className={S.port} />
                  </button>
                );
              })}
            </div>
          ))}
        </div>
      </Box>
      <Stack gap="sm" className={S.summary}>
        <Title order={5}>Dimensions of this metric</Title>
        <Group gap="sm">
          {matches.length === 0 && (
            <Text c="text-secondary">
              No connections yet. Connect a dimension from each component to get
              started.
            </Text>
          )}
          {matches.map((match) => (
            <Button
              key={match.id}
              size="sm"
              variant="default"
              onMouseEnter={() => setHoveredMatch(match.id)}
              onMouseLeave={() => setHoveredMatch(null)}
              aria-label={`Disconnect ${match.name}`}
              onClick={() => {
                onChange(removeMatch(matching, match));
                setSelected(null);
              }}
              rightSection={<Icon name="close" size={12} />}
            >
              {`${Object.values(match.members)
                .map((member) => member.label)
                .filter(
                  (label, index, labels) => labels.indexOf(label) === index,
                )
                .join(" = ")}${match.isComplete ? "" : " · incomplete"}`}
            </Button>
          ))}
        </Group>
        <Text size="sm" c="text-secondary">
          Select a connection above to disconnect it. Only complete connections
          can be used to filter or break out this metric.
        </Text>
      </Stack>
    </Stack>
  );
}
