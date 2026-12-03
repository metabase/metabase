/* eslint-disable boundaries/element-types -- throwaway prototype: drives the real Metric Explorer's breakout. */
import cx from "classnames";
import { type ReactNode, useEffect, useRef, useState } from "react";

import { useMetricsViewerContext } from "metabase/metrics-viewer/context";
import type { DimensionBreakoutInfo } from "metabase/metrics-viewer/types/viewer-state";
import {
  type ViewerDimensionDescriptor,
  getDimensionsByType,
  getScalarDimensionBreakoutLabel,
} from "metabase/metrics-viewer/utils/dimension-breakouts";
import {
  ActionIcon,
  Badge,
  Box,
  Group,
  Icon,
  ScrollArea,
  Select,
  Stack,
  Text,
  TextInput,
  Title,
  Tooltip,
  UnstyledButton,
} from "metabase/ui";
import type { MetricDefinition } from "metabase-lib/metric";

import RowS from "../explorer_v2/DimensionsPanel.module.css";
import type { ColumnSpec } from "../explorer_v3/catalog";
import type { Dimension } from "../explorer_v3/dimensions";

import S from "./DimensionsPanel.module.css";
import { KIND_ICONS } from "./KindIcon";
import { WarningIcon } from "./WarningIcon";
import { matchWarnings } from "./grain";
import {
  type Component,
  type Match,
  type Matching,
  addMatch,
  matchDimensions,
  matchOf,
  removeMatch,
  removedMatches,
  renameMatch,
  restoreMatch,
} from "./matching";
import { ambiguousNamesOf, describeMatch } from "./origin";

const NUMBER = "number";
const MAX_DEFAULT_ATTEMPTS = 5;

/** "A", "A and B", "A, B and C" */
const listOf = (names: string[]) =>
  names.length < 2
    ? names.join("")
    : `${names.slice(0, -1).join(", ")} and ${names[names.length - 1]}`;

// Copied from explorer_v3/DimensionsSidePanel.tsx, where it isn't exported.
function explorerDimensionFor(
  definition: MetricDefinition,
  column: ColumnSpec,
): ViewerDimensionDescriptor | undefined {
  const name = column.column.toLowerCase();
  const via = column.via?.toLowerCase();
  const candidates = [...getDimensionsByType(definition).values()].filter(
    ({ displayName }) => {
      const shown = displayName.toLowerCase();
      return (
        shown === name ||
        shown.endsWith(`→ ${name}`) ||
        shown === column.label.toLowerCase()
      );
    },
  );
  const isSameSource = ({ group, displayName }: ViewerDimensionDescriptor) =>
    via
      ? (group?.displayName.toLowerCase().includes(via) ?? false) ||
        displayName.toLowerCase().includes(via)
      : group?.type !== "connection";
  return candidates.find(isSameSource) ?? candidates[0];
}

/**
 * Prototype: the metric's dimensions, next to the chart. Components that
 * expose the same dimensions pass them all through. When they differ, the
 * list is grouped by component and matching them is the job on show.
 */
export function DimensionsPanel({
  components,
  matching,
  onChange,
  tableOfSource,
  previewRequest,
  compact = false,
  startsOverTime = !compact,
  canRestore = false,
}: {
  previewRequest?: {
    matching: Matching;
    componentId: string;
    dimensionId: string;
  } | null;
  compact?: boolean;
  /** The chart opens on the date dimension, not on the number. */
  startsOverTime?: boolean;
  /** Lists the dimensions the author removed, to add back. */
  canRestore?: boolean;
  components: Component[];
  matching: Matching;
  onChange: (matching: Matching) => void;
  /** The table under a measure the chart reads, to find its breakout. */
  tableOfSource: (sourceId: string) => string | undefined;
}) {
  const {
    isSidebarOpen,
    closeSidebar,
    activeDimensionBreakout,
    formulaEntities,
    selectDimensionBreakout,
    definitions,
    metricSlots,
  } = useMetricsViewerContext();

  const { matches, isPassThrough } = matchDimensions(components, matching);
  const ambiguous = ambiguousNamesOf(components);
  const removed = canRestore ? removedMatches(components, matching) : [];
  const metricDimensions = matches.filter((match) => match.isComplete);

  // The dimension being renamed, by its key.
  const [editing, setEditing] = useState<string | null>(null);
  // A match just made between differently named dimensions asks for a name.
  const [promptedFor, setPromptedFor] = useState(previewRequest ?? null);
  if (
    previewRequest &&
    previewRequest !== promptedFor &&
    previewRequest.matching === matching
  ) {
    setPromptedFor(previewRequest);
    const made = matchOf(
      metricDimensions,
      previewRequest.componentId,
      previewRequest.dimensionId,
    );
    if (made && describeMatch(made, ambiguous).needsName) {
      setEditing(made.key);
    }
  }
  // With no date matched there is no "over time": the chart is the number.
  const defaultDimension = startsOverTime
    ? metricDimensions.find((match) => match.kind === "date")
    : undefined;

  /** The Explorer's breakout for it: what each measure reads, by its own dimension id. */
  const breakoutInfoFor = (match: Match): DimensionBreakoutInfo | null => {
    const columns = Object.values(match.members).flatMap(
      (member) => member.columns,
    );
    const found = metricSlots.flatMap((slot) => {
      const table = tableOfSource(slot.sourceId);
      const column = columns.find((candidate) => candidate.table === table);
      const definition = definitions[slot.sourceId]?.definition;
      const own =
        column && definition ? explorerDimensionFor(definition, column) : null;
      return own ? [{ slotIndex: slot.slotIndex, own }] : [];
    });
    const [first] = found;
    return first
      ? {
          type: first.own.dimensionType,
          label: describeMatch(match, ambiguous).name,
          dimensionMapping: Object.fromEntries(
            found.map(({ slotIndex, own }) => [slotIndex, own.id]),
          ),
        }
      : null;
  };
  const isInChart = (match: Match) => {
    const info = breakoutInfoFor(match);
    const mapping = activeDimensionBreakout?.dimensionMapping;
    return (
      info != null &&
      mapping != null &&
      activeDimensionBreakout?.type !== "scalar" &&
      Object.entries(info.dimensionMapping).every(
        ([slotIndex, id]) => mapping[Number(slotIndex)] === id,
      )
    );
  };
  const activeDimension = metricDimensions.find(isInChart);
  const showInChart = (match: Match) => {
    const info = breakoutInfoFor(match);
    if (info) {
      selectDimensionBreakout(info, { updateExisting: true });
    }
  };
  const showNumber = () =>
    selectDimensionBreakout({
      type: "scalar",
      label: getScalarDimensionBreakoutLabel(),
      dimensionMapping: {},
    });

  // The chart starts on the matched date, or on the number. The Explorer
  // picks its own breakout once its definitions load, so keep at it until
  // ours sticks.
  const defaultKey = defaultDimension?.id ?? NUMBER;
  const applied = useRef<string | null>(null);
  const attempts = useRef(0);
  const entries = Object.values(definitions);
  const loadedCount = entries.filter(
    (entry) => entry.definition != null,
  ).length;
  const isLoaded = entries.length > 0 && loadedCount === entries.length;
  useEffect(() => {
    if (!isLoaded || applied.current === defaultKey) {
      return;
    }
    const isShown = defaultDimension
      ? activeDimension?.id === defaultDimension.id
      : activeDimensionBreakout?.type === "scalar";
    if (isShown || attempts.current >= MAX_DEFAULT_ATTEMPTS) {
      applied.current = defaultKey;
      attempts.current = 0;
      return;
    }
    // After the Explorer's own effects, which pick Time in the same commit.
    const timeout = setTimeout(() => {
      attempts.current += 1;
      if (defaultDimension) {
        showInChart(defaultDimension);
      } else {
        showNumber();
      }
    });
    return () => clearTimeout(timeout);
    // eslint-disable-next-line react-hooks/exhaustive-deps -- re-run as the Explorer loads
  }, [defaultKey, isLoaded, activeDimensionBreakout?.id, formulaEntities]);

  const lastPreview = useRef<typeof previewRequest>(null);
  useEffect(() => {
    if (
      !isLoaded ||
      !previewRequest ||
      previewRequest === lastPreview.current ||
      previewRequest.matching !== matching
    ) {
      return;
    }
    const match = matchOf(
      metricDimensions,
      previewRequest.componentId,
      previewRequest.dimensionId,
    );
    const info = match && breakoutInfoFor(match);
    if (info) {
      lastPreview.current = previewRequest;
      applied.current = defaultKey;
      selectDimensionBreakout(info, { updateExisting: true });
    }
  });

  // The breakout is picked here, not in the Explorer's sidebar.
  useEffect(() => {
    if (isSidebarOpen) {
      closeSidebar();
    }
  }, [isSidebarOpen, closeSidebar]);

  const toggleBreakout = (match: Match) => {
    applied.current = defaultKey;
    if (match.id === activeDimension?.id) {
      showNumber();
    } else {
      showInChart(match);
    }
  };

  if (compact) {
    return (
      <Stack gap="xs">
        <Group gap="xs" mb="xs">
          <Title order={5}>Dimensions in this metric</Title>
          <Text c="text-secondary" size="sm">
            {metricDimensions.length}
          </Text>
        </Group>
        {metricDimensions.map((match) => {
          const {
            name: label,
            defaultName,
            owner,
          } = describeMatch(match, ambiguous);
          const active = activeDimension?.id === match.id;
          const isEditing = editing === match.key;
          const isTaken = (name: string) =>
            metricDimensions.some(
              (other) =>
                other.key !== match.key &&
                describeMatch(other, ambiguous).name.toLowerCase() ===
                  name.toLowerCase(),
            );
          return (
            <Group
              key={match.id}
              gap={0}
              wrap="nowrap"
              pr="xs"
              className={cx(RowS.row, { [RowS.open]: active })}
            >
              {isEditing ? (
                <Group
                  className={RowS.rowButton}
                  pr="xs"
                  gap="sm"
                  wrap="nowrap"
                >
                  <Icon
                    name={KIND_ICONS[match.kind]}
                    className={RowS.rowIcon}
                  />
                  <NameEditor
                    initial={label}
                    hint={defaultName}
                    isTaken={isTaken}
                    onCancel={() => setEditing(null)}
                    onCommit={(name) => {
                      setEditing(null);
                      // The name it had anyway isn't one the author gave.
                      onChange(
                        renameMatch(
                          matching,
                          match,
                          name === defaultName ? "" : name,
                        ),
                      );
                    }}
                  />
                </Group>
              ) : (
                <UnstyledButton
                  className={RowS.rowButton}
                  pr="xs"
                  aria-pressed={active}
                  disabled={!breakoutInfoFor(match)}
                  onClick={() => toggleBreakout(match)}
                >
                  <Icon
                    name={KIND_ICONS[match.kind]}
                    className={RowS.rowIcon}
                  />
                  <Text truncate className={RowS.rowName} title={label}>
                    {label}
                  </Text>
                  {owner && (
                    <Text size="sm" c="text-secondary" flex="none">
                      {owner}
                    </Text>
                  )}
                  <WarningIcon
                    size={14}
                    warnings={matchWarnings(match, components)}
                  />
                  {active && (
                    <Badge
                      variant="light"
                      color="brand"
                      flex="none"
                      leftSection={<Icon name="arrow_split" size={12} />}
                    >
                      Breakout
                    </Badge>
                  )}
                </UnstyledButton>
              )}
              {!isEditing && (
                <Tooltip label="Rename">
                  <ActionIcon
                    variant="subtle"
                    c="text-secondary"
                    size="sm"
                    aria-label={`Rename ${label}`}
                    onClick={() => setEditing(match.key)}
                  >
                    <Icon name="pencil" size={14} />
                  </ActionIcon>
                </Tooltip>
              )}
              <ActionIcon
                variant="subtle"
                c="text-secondary"
                size="sm"
                aria-label={`Disconnect ${label}`}
                onClick={() => {
                  if (active) {
                    showNumber();
                  }
                  onChange(removeMatch(matching, match));
                }}
              >
                <Icon name="close" size={14} />
              </ActionIcon>
            </Group>
          );
        })}
        {metricDimensions.length === 0 && !canRestore && (
          <Text size="sm" c="text-secondary">
            Connect a dimension across all components to preview a breakdown.
          </Text>
        )}
        {removed.length > 0 && (
          <>
            <Group gap="xs" mt="md" mb="xs">
              <Title order={5}>Removed</Title>
              <Text c="text-secondary" size="sm">
                {removed.length}
              </Text>
            </Group>
            {removed.map((match) => {
              const { name } = describeMatch(match, ambiguous);
              return (
                <Group
                  key={match.id}
                  gap="sm"
                  wrap="nowrap"
                  px="md"
                  py="sm"
                  className={cx(RowS.row, RowS.available)}
                >
                  <Icon
                    name={KIND_ICONS[match.kind]}
                    c="text-secondary"
                    flex="none"
                  />
                  <Text flex={1} miw={0} truncate c="text-secondary">
                    {name}
                  </Text>
                  <Tooltip label="Add back">
                    <ActionIcon
                      variant="subtle"
                      c="text-secondary"
                      size="sm"
                      aria-label={`Add back ${name}`}
                      onClick={() => onChange(restoreMatch(matching, match))}
                    >
                      <Icon name="add" size={14} />
                    </ActionIcon>
                  </Tooltip>
                </Group>
              );
            })}
          </>
        )}
      </Stack>
    );
  }

  if (components.length === 0) {
    return (
      <Text p="lg" c="text-secondary">
        Add a measure or a metric to see its dimensions.
      </Text>
    );
  }

  const names = components.map((component) => component.name);
  const candidatesFor = (other: Component, dimension: Dimension) =>
    other.dimensions.filter(
      (candidate) =>
        candidate.kind === dimension.kind &&
        !matchOf(matches, other.id, candidate.id),
    );
  /** 0: still to match, 1: matched, 2: nothing to match it with. */
  const rankOf = (component: Component, dimension: Dimension) => {
    if (matchOf(matches, component.id, dimension.id)?.isComplete) {
      return 1;
    }
    const hasCandidates = components.some(
      (other) =>
        other.id !== component.id && candidatesFor(other, dimension).length > 0,
    );
    return hasCandidates ? 0 : 2;
  };
  const todoCount = components
    .flatMap((component) =>
      component.dimensions.map((dimension) => rankOf(component, dimension)),
    )
    .filter((rank) => rank === 0).length;

  const passThroughText =
    components.length === 1
      ? `${names[0]} is the only component, so this metric has all of its dimensions.`
      : `${listOf(names)} have the same dimensions, so this metric gets all of them. Nothing to match.`;
  const doneText = isPassThrough
    ? passThroughText
    : `${metricDimensions.length} matched · nothing left to match.`;

  return (
    <ScrollArea h="100%">
      <Stack gap="lg" p="lg">
        {isPassThrough || todoCount === 0 ? (
          <Group gap="sm" wrap="nowrap" align="flex-start">
            <Icon name="check" c="feedback-positive" mt={2} flex="none" />
            <Text>{doneText}</Text>
          </Group>
        ) : (
          <Stack gap="xs" className={S.job}>
            <Group gap="sm" wrap="nowrap">
              <Icon name="warning" c="feedback-warning" flex="none" />
              <Title order={5}>Match dimensions</Title>
            </Group>
            <Text>
              {`${listOf(names)} don’t have the same dimensions. Match the ones that mean the same thing: this metric can only be broken out by a dimension every component has.`}
            </Text>
            <Text fw="bold">
              {`${metricDimensions.length} matched · ${todoCount} still to match`}
            </Text>
          </Stack>
        )}
        <Section
          title="Dimensions of this metric"
          count={metricDimensions.length}
        >
          {metricDimensions.length === 0 && (
            <Text c="text-secondary">
              None yet. Match a dimension of each component below.
            </Text>
          )}
          {metricDimensions.map((match) => (
            <MetricDimensionRow
              key={match.id}
              match={match}
              isActive={match.id === activeDimension?.id}
              canBreakOut={breakoutInfoFor(match) != null}
              onClick={() => toggleBreakout(match)}
            />
          ))}
        </Section>
        {!isPassThrough &&
          components.map((component) => (
            <Section
              key={component.id}
              title={`${component.name} has these dimensions`}
              count={component.dimensions.length}
            >
              {component.dimensions
                .toSorted((a, b) => rankOf(component, a) - rankOf(component, b))
                .map((dimension) => {
                  const match = matchOf(matches, component.id, dimension.id);
                  return (
                    <Box
                      key={dimension.id}
                      className={cx(S.row, {
                        [S.todo]: rankOf(component, dimension) === 0,
                      })}
                    >
                      <Group gap="sm" wrap="nowrap">
                        <Icon
                          name={KIND_ICONS[dimension.kind]}
                          c="text-secondary"
                          flex="none"
                        />
                        <Text flex={1} miw={0} truncate="end">
                          {dimension.label}
                        </Text>
                        {match && (
                          <Tooltip label="Unmatch">
                            <ActionIcon
                              aria-label="Unmatch"
                              variant="subtle"
                              c="text-secondary"
                              size="sm"
                              onClick={() =>
                                onChange(removeMatch(matching, match))
                              }
                            >
                              <Icon name="close" size={12} />
                            </ActionIcon>
                          </Tooltip>
                        )}
                      </Group>
                      {components
                        .filter((other) => other.id !== component.id)
                        .map((other) => {
                          const partner = match?.members[other.id];
                          const candidates = candidatesFor(other, dimension);
                          if (partner) {
                            return (
                              <Group key={other.id} gap="xs" wrap="nowrap">
                                <Icon
                                  name="link"
                                  size={12}
                                  c="text-secondary"
                                  flex="none"
                                />
                                <Text size="sm" c="text-secondary">
                                  {`Matched with ${partner.label} of ${other.name}`}
                                </Text>
                              </Group>
                            );
                          }
                          if (candidates.length === 0) {
                            return (
                              <Text key={other.id} size="sm" c="text-secondary">
                                {`Nothing in ${other.name} to match it with`}
                              </Text>
                            );
                          }
                          return (
                            <Select
                              key={other.id}
                              size="sm"
                              aria-label={`Match ${dimension.label} with a dimension of ${other.name}`}
                              placeholder={`Match with a dimension of ${other.name}`}
                              data={candidates.map((candidate) => ({
                                value: candidate.id,
                                label: candidate.label,
                              }))}
                              value={null}
                              onChange={(id) => {
                                if (id) {
                                  onChange(
                                    addMatch(
                                      matching,
                                      match,
                                      {
                                        componentId: component.id,
                                        dimensionId: dimension.id,
                                      },
                                      {
                                        componentId: other.id,
                                        dimensionId: id,
                                      },
                                    ),
                                  );
                                }
                              }}
                            />
                          );
                        })}
                    </Box>
                  );
                })}
            </Section>
          ))}
      </Stack>
    </ScrollArea>
  );
}

/** The dimension's name as a field: Enter or leaving it keeps the name, Escape drops the change. */
function NameEditor({
  initial,
  hint,
  isTaken,
  onCommit,
  onCancel,
}: {
  initial: string;
  /** The name it gets when the field is left empty. */
  hint: string;
  isTaken: (name: string) => boolean;
  onCommit: (name: string) => void;
  onCancel: () => void;
}) {
  const [value, setValue] = useState(initial);
  const name = value.trim();
  const error = isTaken(name) ? "Another dimension has this name" : undefined;
  const commit = () => (error ? onCancel() : onCommit(name));
  return (
    <TextInput
      flex={1}
      size="sm"
      aria-label="Dimension name"
      placeholder={hint}
      value={value}
      error={error}
      autoFocus
      onFocus={(event) => event.currentTarget.select()}
      onChange={(event) => setValue(event.currentTarget.value)}
      onBlur={commit}
      onKeyDown={(event) => {
        if (event.key === "Enter" && !error) {
          onCommit(name);
        }
        if (event.key === "Escape") {
          onCancel();
        }
      }}
    />
  );
}

function Section({
  title,
  count,
  children,
}: {
  title: string;
  count: number;
  children: ReactNode;
}) {
  return (
    <Box>
      <Group gap="xs" mb="sm">
        <Title order={5}>{title}</Title>
        <Text c="text-secondary" size="sm">
          {count}
        </Text>
      </Group>
      <Stack gap="sm">{children}</Stack>
    </Box>
  );
}

function MetricDimensionRow({
  match,
  isActive,
  canBreakOut,
  onClick,
}: {
  match: Match;
  isActive: boolean;
  /** The chart has a breakout for it. */
  canBreakOut: boolean;
  onClick: () => void;
}) {
  // Named differently in a component: say which ones it stands for.
  const labels = [
    ...new Set(Object.values(match.members).map((member) => member.label)),
  ];
  return (
    <Box
      className={cx(S.row, {
        [S.clickable]: canBreakOut,
        [S.active]: isActive,
      })}
      role={canBreakOut ? "button" : undefined}
      tabIndex={canBreakOut ? 0 : undefined}
      onClick={canBreakOut ? onClick : undefined}
    >
      <Group gap="sm" wrap="nowrap">
        <Icon name={KIND_ICONS[match.kind]} c="text-secondary" flex="none" />
        <Text flex={1} miw={0} truncate="end">
          {labels.length > 1 ? labels.join(" = ") : match.name}
        </Text>
        {isActive && (
          <Badge
            variant="light"
            color="brand"
            flex="none"
            leftSection={<Icon name="arrow_split" size={12} />}
          >
            Breakout
          </Badge>
        )}
      </Group>
    </Box>
  );
}
