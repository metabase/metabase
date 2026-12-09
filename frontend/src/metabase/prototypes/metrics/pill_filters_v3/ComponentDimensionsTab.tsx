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
  country: "location",
  state: "location",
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

const kindOf = (pill: Pill, label: string | undefined) =>
  pill.dimensions.find((d) => d.label === label)?.kind;

/**
 * Picking a dimension of another type switches the whole dimension to that
 * type: other measures' picks that no longer match are swapped for their
 * dimension of the same name and new type, or cleared ("").
 */
function alignPicks(
  pills: Pill[],
  current: Record<string, string | undefined>,
  pillId: string,
  label: string,
) {
  const pill = pills.find((p) => p.id === pillId);
  const kind = pill && kindOf(pill, label);
  return Object.fromEntries(
    pills.map((other) => {
      if (other.id === pillId) {
        return [other.id, label];
      }
      const pick = current[other.id];
      if (!pick || kindOf(other, pick) === kind) {
        return [other.id, pick ?? ""];
      }
      const swap = other.dimensions.find(
        (d) => d.kind === kind && d.label === label,
      );
      return [other.id, swap?.label ?? ""];
    }),
  );
}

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
  withAddButton = false,
}: {
  pills: Pill[];
  dimensions: MetricDimensions;
  state: MatchState;
  onChangeState: (state: MatchState) => void;
  /** Dimensions variant: no list of the rest, + Add builds one from each measure's dimension. */
  withAddButton?: boolean;
}) {
  const [selectedId, setSelectedIdState] = useState<string | null>(null);
  const [custom, setCustom] = useState<Dimension[]>([]);
  const [isAdding, setIsAdding] = useState(false);
  const setSelectedId = (id: string | null) => {
    setIsAdding(false);
    setSelectedIdState(id);
  };
  const [checked, setChecked] = useState<Set<string>>(new Set());
  const [drag, setDrag] = useState<DragItem | null>(null);
  const [overZone, setOverZone] = useState<Section | null>(null);
  const [search, setSearch] = useState("");

  // A column picked to complete another dimension isn't listed again on its own.
  const isPickedElsewhere = (dimension: Dimension) =>
    pills.some((pill) => {
      const own = pillDimensionFor(pill, dimension)?.label;
      return (
        own != null &&
        Object.entries(state.picks).some(
          ([id, picks]) => id !== dimension.id && picks[pill.id] === own,
        )
      );
    });
  const rows: Row[] = [
    ...dimensions.mapped,
    ...dimensions.suggested,
    ...dimensions.unshared.map(({ dimension }) => dimension),
    ...custom,
  ].map((dimension) => ({
    dimension: {
      ...dimension,
      kind: state.kinds[dimension.id] ?? dimension.kind,
    },
    sources: Object.fromEntries(
      pills.map((pill) => {
        const pick = state.picks[dimension.id]?.[pill.id];
        return [
          pill.id,
          pick === ""
            ? undefined
            : (pick ?? pillDimensionFor(pill, dimension)?.label),
        ];
      }),
    ),
  }));
  const rowById = new Map(rows.map((row) => [row.dimension.id, row]));
  const isIncomplete = (row: Row) =>
    pills.some((pill) => row.sources[pill.id] == null);
  const addedIds = (
    state.added ?? dimensions.mapped.map((dimension) => dimension.id)
  ).filter((id) => rowById.has(id));
  const defaultId = state.defaultId ?? addedIds[0];
  const labelOf = (row: Row) => {
    const sourceNames = [
      ...new Set(Object.values(row.sources).filter((name) => name != null)),
    ];
    return (
      state.names[row.dimension.id] ??
      (sourceNames.length > 1 ? sourceNames.join(", ") : row.dimension.label)
    );
  };
  const matchesSearch = (row: Row) =>
    labelOf(row).toLowerCase().includes(search.trim().toLowerCase());
  const added = addedIds.flatMap((id) => rowById.get(id) ?? []);
  const available = rows.filter(
    (row) =>
      !addedIds.includes(row.dimension.id) && !isPickedElsewhere(row.dimension),
  );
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

  const handleCreate = (name: string, picks: Record<string, string>) => {
    const id = `custom-${custom.length + 1}`;
    const [firstPill] = pills;
    const kind =
      firstPill?.dimensions.find((d) => d.label === picks[firstPill.id])
        ?.kind ?? "string";
    setCustom((prev) => [
      ...prev,
      { id, label: name, kind, tier: "field", columns: [] },
    ]);
    onChangeState({
      ...state,
      added: [...addedIds, id],
      names: { ...state.names, [id]: name },
      picks: { ...state.picks, [id]: picks },
    });
    setSelectedId(id);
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

  // CSSProperties has no index signature for custom properties.
  const trailingStyle = {
    "--table-col-width": `${DEFAULT_BADGE_W}px`,
  } as CSSProperties;

  return (
    <Paper withBorder shadow="none" className={RealS.root} h={680}>
      <Flex className={RealS.columns}>
        <Stack className={RealS.column} gap="lg">
          <TextInput
            display={withAddButton ? "none" : undefined}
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
                          ? "Pick the matching dimension of each component"
                          : undefined
                      }
                      checked={checked.has(row.dimension.id)}
                      active={
                        !isAdding && row.dimension.id === selected?.dimension.id
                      }
                      isDragging={drag?.ids.includes(row.dimension.id) ?? false}
                      onToggle={() => toggle(row.dimension.id)}
                      onClick={() => setSelectedId(row.dimension.id)}
                      onMove={() => handleRemove([row.dimension.id])}
                      moveIcon={withAddButton ? "trash" : undefined}
                      onDragStart={() => startDrag(row.dimension.id, "added")}
                      onDragEnd={endDrag}
                      onDropBefore={() => dropOnAdded(row.dimension.id)}
                    />
                  ))}
                  {withAddButton && (
                    <Button
                      variant="subtle"
                      leftSection={<Icon name="add" />}
                      style={{ alignSelf: "flex-start" }}
                      onClick={() => setIsAdding(true)}
                    >
                      Add
                    </Button>
                  )}
                </Stack>
              </Box>

              {!withAddButton && (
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
                        checked={checked.has(row.dimension.id)}
                        active={row.dimension.id === selected?.dimension.id}
                        isDragging={
                          drag?.ids.includes(row.dimension.id) ?? false
                        }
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
              )}
            </Stack>
          </ScrollArea>
        </Stack>

        <Divider orientation="vertical" />

        <Box className={RealS.column}>
          {isAdding ? (
            <NewDimensionPanel
              pills={pills}
              onCancel={() => setIsAdding(false)}
              onAdd={handleCreate}
            />
          ) : selected ? (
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
                    [selected.dimension.id]: alignPicks(
                      pills,
                      selected.sources,
                      pillId,
                      label,
                    ),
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
  moveIcon = "sort_arrows",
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
  moveIcon?: IconName;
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
      {!isAvailable && (
        <Checkbox aria-label={label} checked={checked} onChange={onToggle} />
      )}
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
                <Icon name={moveIcon} size={14} />
              </ActionIcon>
            </Tooltip>
          )}
          {!isAvailable && (
            <Icon
              name="grabber"
              c="text-secondary"
              className={cx(S.hoverAction, S.grab)}
            />
          )}
        </Group>
      </Box>
    </Group>
  );
}

const DEFAULT_BADGE_W = 72;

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
        <Text fw="bold">From each component</Text>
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
      <Group gap="sm">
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

/** + Add: a name, and the dimension of each measure behind it. */
function NewDimensionPanel({
  pills,
  onCancel,
  onAdd,
}: {
  pills: Pill[];
  onCancel: () => void;
  onAdd: (name: string, picks: Record<string, string>) => void;
}) {
  const [name, setName] = useState("");
  const [picks, setPicks] = useState<Record<string, string>>({});
  const isComplete =
    name.trim() !== "" && pills.every((pill) => picks[pill.id]);
  const kind = pills
    .map((pill) => kindOf(pill, picks[pill.id]))
    .find((k) => k != null);

  return (
    <Stack gap="lg" h="100%">
      <Title order={4}>New dimension</Title>
      <TextInput
        label="Name"
        placeholder="Dimension name"
        value={name}
        onChange={(event) => setName(event.currentTarget.value)}
        autoFocus
      />
      <Stack gap="sm">
        <Text fw="bold">From each component</Text>
        {pills.map((pill) => (
          <Group key={pill.id} gap="sm" wrap="nowrap">
            <Group gap="xs" w="40%" wrap="nowrap">
              <Icon name="ruler" c="text-secondary" />
              <Text truncate="end">{pill.name}</Text>
            </Group>
            <Select
              flex={1}
              placeholder="Pick its dimension"
              searchable
              data={dimensionOptions(pill.dimensions, kind)}
              value={picks[pill.id] || null}
              leftSection={
                <Icon
                  name={
                    KIND_ICONS[kindOf(pill, picks[pill.id]) ?? kind ?? "string"]
                  }
                  size={14}
                  c="text-secondary"
                />
              }
              onChange={(picked) => {
                if (picked) {
                  setPicks((prev) => alignPicks(pills, prev, pill.id, picked));
                  if (name === "") {
                    setName(picked);
                  }
                }
              }}
            />
          </Group>
        ))}
      </Stack>
      <Group gap="sm">
        <Button onClick={onCancel}>Cancel</Button>
        <Button
          variant="filled"
          disabled={!isComplete}
          onClick={() => onAdd(name.trim(), picks)}
        >
          Add to metric
        </Button>
      </Group>
    </Stack>
  );
}

const KIND_LABELS: Record<Kind, string> = {
  string: "Text",
  number: "Number",
  boolean: "Boolean",
  date: "Date",
  country: "Country",
  state: "State",
};

/** A measure's dimensions of this type first, then the others, each with its type's icon. */
function dimensionOptions(options: Dimension[], kind: Kind | undefined) {
  const toItem = (candidate: Dimension) => ({
    value: candidate.label,
    label: candidate.label,
    icon: KIND_ICONS[candidate.kind],
  });
  const unique = options.filter(
    (candidate, index) =>
      options.findIndex((other) => other.label === candidate.label) === index,
  );
  if (kind == null) {
    return unique.map(toItem);
  }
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
