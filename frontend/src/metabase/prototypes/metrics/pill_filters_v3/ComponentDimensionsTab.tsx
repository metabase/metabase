/* eslint-disable boundaries/element-types -- throwaway prototype: reuses the real Dimensions tab's styles. */
import cx from "classnames";
import { type CSSProperties, type ReactNode, useState } from "react";

import {
  BulkActionBar,
  BulkActionButton,
} from "metabase/common/components/BulkActionBar";
import RealS from "metabase/metrics/components/MetricDimensions/MetricDimensions.module.css";
import {
  ActionIcon,
  Badge,
  Box,
  Button,
  Checkbox,
  Divider,
  Flex,
  Group,
  Icon,
  Paper,
  ScrollArea,
  Select,
  Stack,
  Text,
  TextInput,
  Title,
  Tooltip,
  UnstyledButton,
} from "metabase/ui";
import type { IconName } from "metabase-types/api";

import S from "../dimensions/ImprovedDimensions.module.css";
import type { Kind } from "../explorer_v3/catalog";
import {
  type Dimension,
  type MetricDimensions,
  type Pill,
  pillDimensionFor,
} from "../explorer_v3/dimensions";

const KIND_ICONS: Record<Kind, IconName> = {
  string: "string",
  number: "int",
  boolean: "io",
  date: "calendar",
};

/** The author's edits: what's in the metric, in order, and each measure's dimension picked for one. */
export type MatchState = {
  added: string[] | null;
  defaultId: string | null;
  /** A dimension's type, once a pick of another type changed it. */
  kinds: Record<string, Kind>;
  picks: Record<string, Record<string, string>>;
  names: Record<string, string>;
};

export const EMPTY_MATCH_STATE: MatchState = {
  added: null,
  defaultId: null,
  kinds: {},
  picks: {},
  names: {},
};

type Section = "added" | "available";
type DragItem = { ids: string[]; from: Section };

type Row = {
  dimension: Dimension;
  /** Per measure, the label of its dimension behind this one, if it has one. */
  sources: Record<string, string | undefined>;
};

/** Moves `ids` as one block, keeping their order, before `beforeId` or to the end. */
function moveBlock(order: string[], ids: string[], beforeId?: string) {
  const rest = order.filter((id) => !ids.includes(id));
  const at = beforeId != null ? rest.indexOf(beforeId) : -1;
  rest.splice(at < 0 ? rest.length : at, 0, ...ids);
  return rest;
}

/**
 * Iteration 1's Dimensions tab over the measures of the definition: a
 * dimension that only some measures have needs the others' dimension picked
 * before it works.
 */
export function ComponentDimensionsTab({
  pills,
  dimensions,
  state,
  onChangeState,
}: {
  pills: Pill[];
  dimensions: MetricDimensions;
  state: MatchState;
  onChangeState: (state: MatchState) => void;
}) {
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [checked, setChecked] = useState<Set<string>>(new Set());
  const [drag, setDrag] = useState<DragItem | null>(null);
  const [overZone, setOverZone] = useState<Section | null>(null);
  const [search, setSearch] = useState("");

  const rows: Row[] = [
    ...dimensions.mapped,
    ...dimensions.suggested,
    ...dimensions.unshared.map(({ dimension }) => dimension),
  ].map((dimension) => ({
    dimension: {
      ...dimension,
      kind: state.kinds[dimension.id] ?? dimension.kind,
    },
    sources: Object.fromEntries(
      pills.map((pill) => [
        pill.id,
        state.picks[dimension.id]?.[pill.id] ??
          pillDimensionFor(pill, dimension)?.label,
      ]),
    ),
  }));
  const rowById = new Map(rows.map((row) => [row.dimension.id, row]));
  const isIncomplete = (row: Row) =>
    pills.some((pill) => row.sources[pill.id] == null);
  const addedIds = (
    state.added ?? dimensions.mapped.map((dimension) => dimension.id)
  ).filter((id) => rowById.has(id));
  const defaultId = state.defaultId ?? addedIds[0];
  const labelOf = (row: Row) =>
    state.names[row.dimension.id] ?? row.dimension.label;
  const matchesSearch = (row: Row) =>
    labelOf(row).toLowerCase().includes(search.trim().toLowerCase());
  const added = addedIds.flatMap((id) => rowById.get(id) ?? []);
  const available = rows.filter((row) => !addedIds.includes(row.dimension.id));
  const shownAdded = added.filter(matchesSearch);
  const shownAvailable = available.filter(matchesSearch);
  const selected =
    rows.find((row) => row.dimension.id === selectedId) ?? added[0];
  const checkedAdded = addedIds.filter((id) => checked.has(id));
  const checkedAvailable = available
    .filter((row) => !isIncomplete(row))
    .map((row) => row.dimension.id)
    .filter((id) => checked.has(id));
  const checkedCount = checkedAdded.length + checkedAvailable.length;

  const setAdded = (next: string[]) => onChangeState({ ...state, added: next });

  const uncheck = (ids: string[]) =>
    setChecked((prev) => new Set([...prev].filter((id) => !ids.includes(id))));

  const toggle = (id: string) =>
    setChecked((prev) => {
      const next = new Set(prev);
      if (!next.delete(id)) {
        next.add(id);
      }
      return next;
    });

  const handleAdd = (requested: string[], beforeId?: string) => {
    const ids = requested.filter((id) => {
      const row = rowById.get(id);
      return row != null && !isIncomplete(row);
    });
    if (ids.length === 0) {
      return;
    }
    uncheck(ids);
    setAdded(moveBlock([...addedIds, ...ids], ids, beforeId));
    setSelectedId(ids[0]);
  };

  const handleRemove = (ids: string[]) => {
    uncheck(ids);
    setAdded(addedIds.filter((id) => !ids.includes(id)));
  };

  const startDrag = (id: string, from: Section) => {
    const sectionChecked = from === "added" ? checkedAdded : checkedAvailable;
    setDrag({ ids: sectionChecked.includes(id) ? sectionChecked : [id], from });
  };

  const endDrag = () => {
    setDrag(null);
    setOverZone(null);
  };

  const dropOnAdded = (beforeId?: string) => {
    if (drag?.from === "added") {
      setAdded(moveBlock(addedIds, drag.ids, beforeId));
    } else if (drag?.from === "available") {
      handleAdd(drag.ids, beforeId);
    }
    endDrag();
  };

  const dropOnAvailable = () => {
    if (drag?.from === "added") {
      handleRemove(drag.ids);
    }
    endDrag();
  };

  const zoneProps = (zone: Section, onDrop: () => void) => ({
    className: cx(S.zone, {
      [S.zoneOver]: overZone === zone && drag != null && drag.from !== zone,
    }),
    onDragOver: (event: React.DragEvent) => {
      event.preventDefault();
      setOverZone(zone);
    },
    onDragLeave: () => setOverZone(null),
    onDrop: (event: React.DragEvent) => {
      event.preventDefault();
      onDrop();
    },
  });

  /** The measures that have it, for a dimension some measures lack. */
  const measuresOf = (row: Row) =>
    isIncomplete(row)
      ? pills
          .filter((pill) => row.sources[pill.id] != null)
          .map((pill) => pill.name)
          .join(", ")
      : undefined;
  // CSSProperties has no index signature for custom properties.
  const trailingStyle = {
    "--table-col-width": `${Math.max(
      getTrailingWidth(available.map(measuresOf)),
      DEFAULT_BADGE_W,
    )}px`,
  } as CSSProperties;

  return (
    <Paper withBorder shadow="none" className={RealS.root} mt="md" h={680}>
      <Flex className={RealS.columns}>
        <Stack className={RealS.column} gap="lg">
          <TextInput
            leftSection={<Icon name="search" />}
            placeholder="Search…"
            value={search}
            onChange={(event) => setSearch(event.currentTarget.value)}
          />
          <ScrollArea
            classNames={{
              viewport: RealS.scrollAreaViewport,
              root: RealS.scrollArea,
            }}
          >
            <Stack gap="xl" style={trailingStyle}>
              <Box {...zoneProps("added", () => dropOnAdded())}>
                <SectionTitle
                  title="Dimensions of this metric"
                  count={added.length}
                />
                <Stack gap="sm">
                  {shownAdded.length === 0 && (
                    <EmptyZone>
                      Drag dimensions here to add them to this metric.
                    </EmptyZone>
                  )}
                  {shownAdded.map((row) => (
                    <DimensionRow
                      key={row.dimension.id}
                      section="added"
                      row={row}
                      label={labelOf(row)}
                      isDefault={row.dimension.id === defaultId}
                      warning={
                        isIncomplete(row)
                          ? "Pick the matching dimension of each measure"
                          : undefined
                      }
                      checked={checked.has(row.dimension.id)}
                      active={row.dimension.id === selected?.dimension.id}
                      isDragging={drag?.ids.includes(row.dimension.id) ?? false}
                      onToggle={() => toggle(row.dimension.id)}
                      onClick={() => setSelectedId(row.dimension.id)}
                      onMove={() => handleRemove([row.dimension.id])}
                      onDragStart={() => startDrag(row.dimension.id, "added")}
                      onDragEnd={endDrag}
                      onDropBefore={() => dropOnAdded(row.dimension.id)}
                    />
                  ))}
                </Stack>
              </Box>

              <Box {...zoneProps("available", dropOnAvailable)}>
                <SectionTitle
                  title="Dimensions not in this metric"
                  count={available.length}
                />
                <Stack gap="sm">
                  {shownAvailable.length === 0 && (
                    <EmptyZone>Every dimension is in this metric.</EmptyZone>
                  )}
                  {shownAvailable.map((row) => (
                    <DimensionRow
                      key={row.dimension.id}
                      section="available"
                      row={row}
                      label={labelOf(row)}
                      trailing={measuresOf(row)}
                      checked={checked.has(row.dimension.id)}
                      active={row.dimension.id === selected?.dimension.id}
                      isDragging={drag?.ids.includes(row.dimension.id) ?? false}
                      onToggle={() => toggle(row.dimension.id)}
                      onClick={() => setSelectedId(row.dimension.id)}
                      onMove={
                        isIncomplete(row)
                          ? undefined
                          : () => handleAdd([row.dimension.id])
                      }
                      onDragStart={() =>
                        startDrag(row.dimension.id, "available")
                      }
                      onDragEnd={endDrag}
                    />
                  ))}
                </Stack>
              </Box>
            </Stack>
          </ScrollArea>
        </Stack>

        <Divider orientation="vertical" />

        <Box className={RealS.column}>
          {selected ? (
            <SettingsPanel
              key={selected.dimension.id}
              row={selected}
              label={labelOf(selected)}
              pills={pills}
              isAdded={addedIds.includes(selected.dimension.id)}
              isDefault={selected.dimension.id === defaultId}
              isIncomplete={isIncomplete(selected)}
              onAdd={() => handleAdd([selected.dimension.id])}
              onRemove={() => handleRemove([selected.dimension.id])}
              onSetDefault={() =>
                onChangeState({ ...state, defaultId: selected.dimension.id })
              }
              onRename={(name) =>
                onChangeState({
                  ...state,
                  names: { ...state.names, [selected.dimension.id]: name },
                })
              }
              onPick={(pillId, label, kind) =>
                onChangeState({
                  ...state,
                  kinds: { ...state.kinds, [selected.dimension.id]: kind },
                  picks: {
                    ...state.picks,
                    [selected.dimension.id]: {
                      ...state.picks[selected.dimension.id],
                      [pillId]: label,
                    },
                  },
                })
              }
            />
          ) : (
            <Text c="text-secondary">
              Add a dimension to see its settings here.
            </Text>
          )}
        </Box>
      </Flex>

      <BulkActionBar
        opened={checkedCount > 0}
        message={
          checkedCount === 1
            ? "1 dimension selected"
            : `${checkedCount} dimensions selected`
        }
      >
        {checkedAvailable.length > 0 && (
          <BulkActionButton onClick={() => handleAdd(checkedAvailable)}>
            Add to metric
          </BulkActionButton>
        )}
        {checkedAdded.length > 0 && (
          <BulkActionButton onClick={() => handleRemove(checkedAdded)}>
            Remove from metric
          </BulkActionButton>
        )}
        <UnstyledButton
          aria-label="Clear selection"
          c="tooltip-text"
          display="flex"
          ml="xs"
          onClick={() => setChecked(new Set())}
        >
          <Icon name="close" />
        </UnstyledButton>
      </BulkActionBar>
    </Paper>
  );
}

function SectionTitle({ title, count }: { title: string; count: number }) {
  return (
    <Group gap="xs" mb="sm">
      <Title order={5}>{title}</Title>
      <Text c="text-secondary" size="sm">
        {count}
      </Text>
    </Group>
  );
}

function EmptyZone({ children }: { children: ReactNode }) {
  return (
    <Text c="text-secondary" size="sm" className={S.emptyZone}>
      {children}
    </Text>
  );
}

function DimensionRow({
  section,
  row,
  label,
  trailing,
  warning,
  isDefault = false,
  checked,
  active = false,
  isDragging,
  onToggle,
  onClick,
  onMove,
  onDragStart,
  onDragEnd,
  onDropBefore,
}: {
  section: Section;
  row: Row;
  label: string;
  trailing?: string;
  warning?: string;
  isDefault?: boolean;
  checked: boolean;
  active?: boolean;
  isDragging: boolean;
  onToggle: () => void;
  onClick: () => void;
  onMove?: () => void;
  onDragStart: () => void;
  onDragEnd: () => void;
  onDropBefore?: () => void;
}) {
  const [isOver, setIsOver] = useState(false);
  const isAvailable = section === "available";
  return (
    <Group
      gap="sm"
      wrap="nowrap"
      draggable
      onDragStart={onDragStart}
      onDragEnd={onDragEnd}
      onDragOver={
        onDropBefore &&
        ((event) => {
          event.preventDefault();
          setIsOver(true);
        })
      }
      onDragLeave={() => setIsOver(false)}
      onDrop={
        onDropBefore &&
        ((event) => {
          event.preventDefault();
          event.stopPropagation();
          setIsOver(false);
          onDropBefore();
        })
      }
      className={cx(RealS.row, S.row, {
        [RealS.rowActive]: active,
        [S.availableRow]: isAvailable,
        [S.dragging]: isDragging,
        [S.dropBefore]: isOver,
      })}
    >
      <Checkbox aria-label={label} checked={checked} onChange={onToggle} />
      <UnstyledButton className={RealS.rowButton} onClick={onClick}>
        <Group gap="sm" wrap="nowrap">
          <Icon name={KIND_ICONS[row.dimension.kind]} c="text-secondary" />
          <Text
            miw={0}
            flex={1}
            truncate="end"
            c={isAvailable ? "text-secondary" : undefined}
          >
            {label}
          </Text>
          {warning && (
            <Icon name="warning" c="feedback-warning" tooltip={warning} />
          )}
        </Group>
      </UnstyledButton>
      <Box className={S.trailing}>
        {isDefault && (
          <Group justify="flex-end" className={S.table}>
            <Badge variant="light">Default</Badge>
          </Group>
        )}
        {trailing && (
          <Text
            size="sm"
            c="text-secondary"
            truncate="end"
            ta="right"
            className={S.table}
          >
            {trailing}
          </Text>
        )}
        <Group gap="sm" wrap="nowrap" className={cx(S.hoverAction, S.actions)}>
          {onMove && (
            <Tooltip
              label={isAvailable ? "Add to metric" : "Remove from metric"}
            >
              <ActionIcon
                className={S.hoverAction}
                aria-label={
                  isAvailable ? "Add to metric" : "Remove from metric"
                }
                variant="subtle"
                c="text-secondary"
                size="sm"
                onClick={onMove}
              >
                <Icon name="sort_arrows" size={14} />
              </ActionIcon>
            </Tooltip>
          )}
          <Icon
            name="grabber"
            c="text-secondary"
            className={cx(S.hoverAction, S.grab)}
          />
        </Group>
      </Box>
    </Group>
  );
}

const DEFAULT_BADGE_W = 72;

let measureCanvas: HTMLCanvasElement | undefined;

/** Width of the widest trailing label, so the column hugs it. */
function getTrailingWidth(labels: (string | undefined)[]): number {
  measureCanvas ??= document.createElement("canvas");
  const ctx = measureCanvas.getContext("2d");
  if (!ctx) {
    return 0;
  }
  const rootPx = parseFloat(
    getComputedStyle(document.documentElement).fontSize,
  );
  ctx.font = `400 ${0.875 * rootPx}px ${getComputedStyle(document.body).fontFamily}`;
  const text = Math.max(
    0,
    ...labels.map((label) => (label ? ctx.measureText(label).width : 0)),
  );
  const ACTIONS_W = 56; // the two hover buttons need this much room
  return Math.max(ACTIONS_W, Math.ceil(text) + 4);
}

/** A dimension's name, and the dimension of each measure behind it. */
function SettingsPanel({
  row,
  label,
  pills,
  isAdded,
  isDefault,
  isIncomplete,
  onAdd,
  onRemove,
  onSetDefault,
  onRename,
  onPick,
}: {
  row: Row;
  label: string;
  pills: Pill[];
  isAdded: boolean;
  isDefault: boolean;
  isIncomplete: boolean;
  onAdd: () => void;
  onRemove: () => void;
  onSetDefault: () => void;
  onRename: (name: string) => void;
  onPick: (pillId: string, label: string, kind: Kind) => void;
}) {
  return (
    <Stack gap="lg" h="100%">
      <TextInput
        label="Name"
        value={label}
        onChange={(event) => onRename(event.currentTarget.value)}
      />
      <Stack gap="sm">
        <Text fw="bold">From each measure</Text>
        {pills.map((pill) => {
          const value = row.sources[pill.id] ?? null;
          return (
            <Group key={pill.id} gap="sm" wrap="nowrap">
              <Group gap="xs" w="40%" wrap="nowrap">
                <Icon name="ruler" c="text-secondary" />
                <Text truncate="end">{pill.name}</Text>
              </Group>
              <Select
                flex={1}
                placeholder="Pick its dimension"
                error={value == null}
                searchable
                data={dimensionOptions(pill.dimensions, row.dimension.kind)}
                value={value}
                leftSection={
                  <Icon
                    name={
                      KIND_ICONS[
                        pill.dimensions.find(
                          (candidate) => candidate.label === value,
                        )?.kind ?? row.dimension.kind
                      ]
                    }
                    size={14}
                    c="text-secondary"
                  />
                }
                onChange={(picked) => {
                  const kind = pill.dimensions.find(
                    (candidate) => candidate.label === picked,
                  )?.kind;
                  if (picked && kind) {
                    onPick(pill.id, picked, kind);
                  }
                }}
              />
            </Group>
          );
        })}
      </Stack>
      <Group gap="sm" mt="auto">
        {isAdded ? (
          <>
            <Button onClick={onRemove}>Remove from metric</Button>
            <Button disabled={isDefault} onClick={onSetDefault}>
              Set as default
            </Button>
          </>
        ) : (
          <Button disabled={isIncomplete} onClick={onAdd}>
            Add to metric
          </Button>
        )}
      </Group>
    </Stack>
  );
}

const KIND_LABELS: Record<Kind, string> = {
  string: "Text",
  number: "Number",
  boolean: "Boolean",
  date: "Date",
};

/** A measure's dimensions of this type first, then the others, each with its type's icon. */
function dimensionOptions(options: Dimension[], kind: Kind) {
  const toItem = (candidate: Dimension) => ({
    value: candidate.label,
    label: candidate.label,
    icon: KIND_ICONS[candidate.kind],
  });
  const unique = options.filter(
    (candidate, index) =>
      options.findIndex((other) => other.label === candidate.label) === index,
  );
  return [
    {
      group: `${KIND_LABELS[kind]} dimensions`,
      items: unique.filter((c) => c.kind === kind).map(toItem),
    },
    {
      group: "Other types — picking one changes the dimension’s type",
      items: unique.filter((c) => c.kind !== kind).map(toItem),
    },
  ].filter((group) => group.items.length > 0);
}
