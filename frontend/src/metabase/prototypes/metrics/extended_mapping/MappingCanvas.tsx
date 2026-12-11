import { useElementSize } from "@mantine/hooks";
import { useRef, useState } from "react";

import { useLocation } from "metabase/router";
import {
  ActionIcon,
  Box,
  Group,
  Icon,
  Stack,
  Text,
  Tooltip,
} from "metabase/ui";
import type { IconName } from "metabase-types/api";

import type { Dimension } from "../explorer_v3/dimensions";

import { KindIcon } from "./KindIcon";
import S from "./MappingCanvas.module.css";
import { WarningIcon } from "./WarningIcon";
import { matchWarnings } from "./grain";
import {
  type Component,
  type Matching,
  connectDimensions,
  matchDimensions,
  matchOf,
} from "./matching";
import { ambiguousNamesOf, describeDimension } from "./origin";
import { definitionHrefOf } from "./saved";

const MIN_COLUMN_WIDTH = 160;
const MAX_COLUMN_WIDTH = 260;
const HEADER_HEIGHT = 56;
const ROW_HEIGHT = 48;
type Endpoint = { componentId: string; dimension: Dimension };

export function MappingCanvas({
  components,
  matching,
  onChange,
  iconOf = () => "metric",
}: {
  /** Measure or metric; all metrics unless given. */
  iconOf?: (component: Component) => IconName;
  components: Component[];
  matching: Matching;
  onChange: (matching: Matching, endpoint: Endpoint) => void;
}) {
  const { pathname } = useLocation();
  const canvasRef = useRef<HTMLDivElement>(null);
  const [dragLine, setDragLine] = useState<{
    x1: number;
    y1: number;
    x2: number;
    y2: number;
  } | null>(null);
  const [selected, setSelected] = useState<Endpoint | null>(null);
  const [dropTarget, setDropTarget] = useState<Endpoint | null>(null);
  const [hoveredMatch, setHoveredMatch] = useState<string | null>(null);
  const { matches } = matchDimensions(components, matching);
  const ambiguous = ambiguousNamesOf(components);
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
      <Box ref={viewportRef} className={S.viewport} flex={1}>
        <div
          ref={canvasRef}
          className={S.canvas}
          style={{ width, gap, minHeight: height }}
        >
          <svg
            className={S.lines}
            width={width}
            height={height}
            aria-hidden="true"
          >
            {dragLine && (
              <path
                className={`${S.highlightedLine} ${S.dragLine}`}
                d={`M ${dragLine.x1} ${dragLine.y1} C ${dragLine.x1 + (dragLine.x2 - dragLine.x1) / 2} ${dragLine.y1}, ${dragLine.x1 + (dragLine.x2 - dragLine.x1) / 2} ${dragLine.y2}, ${dragLine.x2} ${dragLine.y2}`}
              />
            )}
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
                      matchWarnings(match, components).some(
                        ({ level }) => level === "warning",
                      )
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
                <Group gap="sm" wrap="nowrap" align="flex-start">
                  <Icon
                    name={iconOf(component)}
                    c="text-brand"
                    flex="none"
                    mt={3}
                  />
                  <Text
                    fw="bold"
                    lh="1.25rem"
                    lineClamp={2}
                    title={component.name}
                  >
                    {component.name}
                  </Text>
                  {definitionHrefOf(pathname, component.id) && (
                    <Tooltip label="Open its definition">
                      <ActionIcon
                        component="a"
                        href={definitionHrefOf(pathname, component.id)}
                        target="_blank"
                        variant="subtle"
                        c="text-secondary"
                        size="sm"
                        aria-label={`Open the definition of ${component.name}`}
                      >
                        <Icon name="link" size={14} />
                      </ActionIcon>
                    </Tooltip>
                  )}
                </Group>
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
                  const warnings = match
                    ? matchWarnings(match, components)
                    : [];
                  const described = describeDimension(dimension, ambiguous);
                  const isSelected =
                    selected?.componentId === component.id &&
                    selected.dimension.id === dimension.id;
                  return (
                    <Tooltip
                      key={dimension.id}
                      label={reason}
                      disabled={!isUnavailable}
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
                        data-component-id={component.id}
                        data-dimension-id={dimension.id}
                        onClick={() =>
                          isSelected
                            ? setSelected(null)
                            : handleConnect(endpoint)
                        }
                        onMouseEnter={() => setHoveredMatch(match?.id ?? null)}
                        onMouseLeave={() => setHoveredMatch(null)}
                      >
                        <KindIcon
                          size={14}
                          sides={[
                            {
                              termId: component.id,
                              term: component.name,
                              dimension,
                            },
                          ]}
                        />
                        <span className={S.name}>{described.name}</span>
                        {described.owner && (
                          <span className={S.owner}>{described.owner}</span>
                        )}
                        <WarningIcon size={14} warnings={warnings} />
                        <span
                          className={S.port}
                          onPointerDown={(event) => {
                            if (
                              isUnavailable ||
                              event.button !== 0 ||
                              !canvasRef.current
                            ) {
                              return;
                            }
                            event.stopPropagation();
                            event.preventDefault();
                            event.currentTarget.setPointerCapture(
                              event.pointerId,
                            );
                            const bounds =
                              canvasRef.current.getBoundingClientRect();
                            const port =
                              event.currentTarget.getBoundingClientRect();
                            const x = port.left + port.width / 2 - bounds.left;
                            const y = port.top + port.height / 2 - bounds.top;
                            setSelected(endpoint);
                            setDragLine({ x1: x, y1: y, x2: x, y2: y });
                          }}
                          onPointerMove={(event) => {
                            if (
                              !event.currentTarget.hasPointerCapture(
                                event.pointerId,
                              ) ||
                              !canvasRef.current
                            ) {
                              return;
                            }
                            const bounds =
                              canvasRef.current.getBoundingClientRect();
                            const rows =
                              canvasRef.current.querySelectorAll<HTMLElement>(
                                "[data-component-id][data-dimension-id]",
                              );
                            let nearest: {
                              endpoint: Endpoint;
                              rect: DOMRect;
                              distance: number;
                            } | null = null;
                            for (const row of rows) {
                              const targetComponent = components.find(
                                (item) => item.id === row.dataset.componentId,
                              );
                              const targetDimension =
                                targetComponent?.dimensions.find(
                                  (item) => item.id === row.dataset.dimensionId,
                                );
                              if (!targetComponent || !targetDimension) {
                                continue;
                              }
                              const target = {
                                componentId: targetComponent.id,
                                dimension: targetDimension,
                              };
                              if (!canConnect(target)) {
                                continue;
                              }
                              const rect = row.getBoundingClientRect();
                              const dx = Math.max(
                                rect.left - event.clientX,
                                0,
                                event.clientX - rect.right,
                              );
                              const dy = Math.max(
                                rect.top - event.clientY,
                                0,
                                event.clientY - rect.bottom,
                              );
                              const distance = Math.hypot(dx, dy);
                              if (
                                distance <= 20 &&
                                (!nearest || distance < nearest.distance)
                              ) {
                                nearest = { endpoint: target, rect, distance };
                              }
                            }
                            const snap = nearest;
                            setDropTarget(snap?.endpoint ?? null);
                            setDragLine(
                              (line) =>
                                line && {
                                  ...line,
                                  x2: snap
                                    ? (snap.rect.left + snap.rect.right) / 2 >
                                      line.x1 + bounds.left
                                      ? snap.rect.left - bounds.left
                                      : snap.rect.right - bounds.left
                                    : event.clientX - bounds.left,
                                  y2: snap
                                    ? (snap.rect.top + snap.rect.bottom) / 2 -
                                      bounds.top
                                    : event.clientY - bounds.top,
                                },
                            );
                          }}
                          onPointerUp={(event) => {
                            if (
                              !event.currentTarget.hasPointerCapture(
                                event.pointerId,
                              )
                            ) {
                              return;
                            }
                            event.stopPropagation();
                            if (dropTarget && canConnect(dropTarget)) {
                              handleConnect(dropTarget);
                            } else {
                              setSelected(null);
                            }
                            setDropTarget(null);
                            setDragLine(null);
                          }}
                          onPointerCancel={() => {
                            setSelected(null);
                            setDropTarget(null);
                            setDragLine(null);
                          }}
                          onClick={(event) => event.stopPropagation()}
                        />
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
