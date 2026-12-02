import { useElementSize } from "@mantine/hooks";
import { useState } from "react";

import { Box, Group, Icon, Stack, Text, Title, Tooltip } from "metabase/ui";

import type { Dimension } from "../explorer_v3/dimensions";

import S from "./MappingCanvas.module.css";
import { grainOf, grainPairs, grainWarning, levelOf } from "./grain";
import {
  type Component,
  type Matching,
  connectDimensions,
  matchDimensions,
  matchOf,
} from "./matching";

const MIN_COLUMN_WIDTH = 160;
const MAX_COLUMN_WIDTH = 260;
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
  onChange: (matching: Matching, endpoint: Endpoint) => void;
}) {
  const [selected, setSelected] = useState<Endpoint | null>(null);
  const [dropTarget, setDropTarget] = useState<Endpoint | null>(null);
  const [hoveredMatch, setHoveredMatch] = useState<string | null>(null);
  const { matches } = matchDimensions(components, matching);
  const mixedGrains = grainPairs(components);
  const { ref: viewportRef, width: viewportWidth } = useElementSize();
  const columnCount = Math.max(1, components.length);
  const gap = Math.min(
    160,
    Math.max(
      32,
      Math.floor(
        (viewportWidth - columnCount * MAX_COLUMN_WIDTH) /
          Math.max(1, columnCount - 1),
      ),
    ),
  );
  const columnWidth = Math.max(
    MIN_COLUMN_WIDTH,
    Math.min(
      MAX_COLUMN_WIDTH,
      Math.floor((viewportWidth - gap * (columnCount - 1)) / columnCount),
    ),
  );
  const width = columnCount * columnWidth + (columnCount - 1) * gap;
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
    endpoint.dimension.kind === selected.dimension.kind;
  const unavailableReason = ({ componentId, dimension }: Endpoint) => {
    if (
      components.length > 1 &&
      !components.some(
        (component) =>
          component.id !== componentId &&
          component.dimensions.some((other) => other.kind === dimension.kind),
      )
    ) {
      return `No other component has a ${dimension.kind} dimension to connect to ${dimension.label}.`;
    }
    return undefined;
  };
  const rowRank = (componentId: string, dimension: Dimension) => {
    const index = matches.findIndex(
      (match) => match.members[componentId]?.id === dimension.id,
    );
    return index >= 0
      ? index
      : matches.length +
          Number(Boolean(unavailableReason({ componentId, dimension })));
  };
  const displayedComponents = components.map((component) => ({
    ...component,
    dimensions: component.dimensions.toSorted(
      (a, b) => rowRank(component.id, a) - rowRank(component.id, b),
    ),
  }));
  const handleConnect = (endpoint: Endpoint) => {
    if (unavailableReason(endpoint)) {
      return;
    }
    if (!selected || !canConnect(endpoint)) {
      setSelected(endpoint);
      return;
    }
    onChange(
      connectDimensions(
        matching,
        selectedMatch,
        matchOf(matches, endpoint.componentId, endpoint.dimension.id),
        {
          componentId: selected.componentId,
          dimensionId: selected.dimension.id,
        },
        {
          componentId: endpoint.componentId,
          dimensionId: endpoint.dimension.id,
        },
      ),
      endpoint,
    );
    setSelected(null);
  };

  return (
    <Stack px="xl" pb="xl" h="100%">
      {mixedGrains.map(({ finer, coarser, finerGrain, coarserGrain }) => (
        <Group
          key={`${finer.id}:${coarser.id}`}
          className={S.grainNote}
          gap="sm"
          wrap="nowrap"
          align="flex-start"
          role="note"
        >
          <Icon name="info" c="text-secondary" mt={2} flex="none" />
          <Text size="sm">
            <strong>Mixed grain.</strong>{" "}
            {`One ${coarserGrain} has many ${finerGrain}s. ${finer.name} is totalled per ${finerGrain} and ${coarser.name} per ${coarserGrain}, each by itself before they're combined, so no ${coarserGrain} is counted twice. ${finer.name} can use every ${coarserGrain} dimension; a ${finerGrain}'s own dimensions don't describe ${coarser.name}.`}
          </Text>
        </Group>
      ))}
      <Box ref={viewportRef} className={S.viewport} flex={1}>
        <div className={S.canvas} style={{ width, gap, minHeight: height }}>
          <svg
            className={S.lines}
            width={width}
            height={height}
            aria-hidden="true"
          >
            {matches.flatMap((match) => {
              const endpoints = displayedComponents.flatMap(
                (component, columnIndex) => {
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
                },
              );
              return endpoints.slice(1).map((end, index) => {
                const start = endpoints[index];
                if (!start) {
                  return null;
                }
                const x1 =
                  start.columnIndex * (columnWidth + gap) + columnWidth;
                const x2 = end.columnIndex * (columnWidth + gap);
                const highlighted =
                  hoveredMatch === match.id || selectedMatch?.id === match.id;
                const lineClass = highlighted ? S.highlightedLine : S.line;
                return (
                  <path
                    key={`${match.id}:${index}`}
                    d={`M ${x1} ${start.y} C ${x1 + gap / 2} ${start.y}, ${x2 - gap / 2} ${end.y}, ${x2} ${end.y}`}
                    className={
                      grainWarning(match)
                        ? `${lineClass} ${S.warningLine}`
                        : lineClass
                    }
                  />
                );
              });
            })}
          </svg>
          {displayedComponents.map((component) => (
            <div
              key={component.id}
              className={S.column}
              style={{ width: columnWidth }}
            >
              <div className={S.header}>
                <Group gap="sm">
                  <Icon name="metric" c="text-brand" />
                  <Title order={4}>{component.name}</Title>
                </Group>
                <Text size="sm" c="text-secondary">
                  {[
                    `${component.dimensions.length} dimensions`,
                    grainOf(component) && `one row per ${grainOf(component)}`,
                  ]
                    .filter(Boolean)
                    .join(" · ")}
                </Text>
              </div>
              <div
                className={S.rows}
                style={{ height: component.dimensions.length * ROW_HEIGHT }}
              >
                {component.dimensions.map((dimension, index) => {
                  const endpoint = { componentId: component.id, dimension };
                  const match = matchOf(matches, component.id, dimension.id);
                  const isDropTarget = canConnect(endpoint);
                  const reason = unavailableReason(endpoint);
                  const isUnavailable = reason !== undefined;
                  const warning = match && grainWarning(match);
                  const level = levelOf(dimension);
                  const isSelected =
                    selected?.componentId === component.id &&
                    selected.dimension.id === dimension.id;
                  return (
                    <Tooltip
                      key={dimension.id}
                      label={reason ?? warning}
                      disabled={!isUnavailable && !warning}
                      multiline
                      maw={280}
                      openDelay={250}
                    >
                      <button
                        type="button"
                        className={S.dimension}
                        style={{
                          transform: `translateY(${index * ROW_HEIGHT}px)`,
                        }}
                        data-unavailable={isUnavailable}
                        aria-disabled={isUnavailable}
                        data-selected={isSelected}
                        data-compatible={isDropTarget}
                        data-drop-target={
                          dropTarget?.componentId === component.id &&
                          dropTarget.dimension.id === dimension.id
                        }
                        data-connected={Boolean(match)}
                        aria-pressed={isSelected}
                        aria-label={`${component.name}: ${dimension.label}${match ? ", connected" : ""}`}
                        draggable={!isUnavailable}
                        onDragStart={(event) => {
                          if (isUnavailable) {
                            event.preventDefault();
                            return;
                          }
                          setSelected(endpoint);
                          event.dataTransfer.setData(
                            "text/plain",
                            dimension.id,
                          );
                          event.dataTransfer.effectAllowed = "link";
                        }}
                        onDragOver={(event) => {
                          if (isDropTarget) {
                            event.preventDefault();
                            event.dataTransfer.dropEffect = "link";
                            if (
                              dropTarget?.componentId !== component.id ||
                              dropTarget.dimension.id !== dimension.id
                            ) {
                              setDropTarget(endpoint);
                            }
                          }
                        }}
                        onDragLeave={(event) => {
                          const row = event.currentTarget;
                          if (
                            event.relatedTarget instanceof Node &&
                            row.contains(event.relatedTarget)
                          ) {
                            return;
                          }
                          setDropTarget((target) =>
                            target?.componentId === component.id &&
                            target.dimension.id === dimension.id
                              ? null
                              : target,
                          );
                        }}
                        onDrop={(event) => {
                          event.preventDefault();
                          setDropTarget(null);
                          if (canConnect(endpoint)) {
                            handleConnect(endpoint);
                          }
                        }}
                        onDragEnd={() => {
                          setDropTarget(null);
                          setSelected(null);
                        }}
                        onClick={() =>
                          isSelected
                            ? setSelected(null)
                            : handleConnect(endpoint)
                        }
                        onMouseEnter={() => setHoveredMatch(match?.id ?? null)}
                        onMouseLeave={() => setHoveredMatch(null)}
                      >
                        <Icon
                          name={
                            dimension.kind === "date" ? "calendar" : "string"
                          }
                          size={14}
                        />
                        <span>{dimension.label}</span>
                        {mixedGrains.length > 0 && level && (
                          <span className={S.level}>{`per ${level}`}</span>
                        )}
                        {warning && (
                          <Icon
                            name="warning"
                            size={14}
                            c="feedback-warning"
                            flex="none"
                          />
                        )}
                        <span className={S.port} />
                      </button>
                    </Tooltip>
                  );
                })}
              </div>
              {selected &&
                component.id !== selected.componentId &&
                !selectedMatch?.members[component.id] &&
                !component.dimensions.some((dimension) =>
                  canConnect({ componentId: component.id, dimension }),
                ) && (
                  <Text size="sm" c="text-secondary" mt="sm" role="status">
                    No compatible dimension in {component.name}.
                  </Text>
                )}
            </div>
          ))}
        </div>
      </Box>
    </Stack>
  );
}
