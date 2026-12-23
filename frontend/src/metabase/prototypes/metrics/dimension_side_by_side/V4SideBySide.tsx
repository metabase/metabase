import { type ReactNode, useState } from "react";

import { ListSearchField } from "metabase/common/components/ListSearchField";
import {
  ActionIcon,
  Box,
  Group,
  Icon,
  Menu,
  Text,
  TextInput,
  Tooltip,
  UnstyledButton,
} from "metabase/ui";

import type { Dimension } from "../explorer_v3/dimensions";
import { KIND_ICONS } from "../extended_mapping/KindIcon";

import S from "./V4SideBySide.module.css";
import {
  type MetricDimension,
  type SideBySideExample,
  type Term,
  autoMatches,
  isUnmatchable,
  namesakesOf,
} from "./data";

type Endpoint = {
  termId: string;
  dimension: Dimension;
  /** The metric's dimension it's dragged out of. */
  from?: MetricDimension;
};

const NAME_COLUMN = "12rem";
const COMPONENT_COLUMN = "minmax(11rem, 1fr)";
const NAME_PLACEHOLDER = "Name this dimension";

const isEmpty = (dimension: MetricDimension) =>
  Object.keys(dimension.members).length === 0;

/**
 * Components side by side, the metric's dimensions as rows across them: one
 * row per dimension, a cell per component. Below, each component's columns
 * not in the metric: click one, then its match in another component.
 */
export function V4SideBySide({ example }: { example: SideBySideExample }) {
  const terms = example.terms;
  const [dimensions, setDimensions] = useState(() => autoMatches(terms));
  const [selected, setSelected] = useState<Endpoint | null>(null);
  const [editingId, setEditingId] = useState<string | null>(null);
  const [dragging, setDragging] = useState<Endpoint | null>(null);
  const taken = new Set(
    dimensions.flatMap(({ members }) => Object.values(members)),
  );
  const gridTemplateColumns = `${NAME_COLUMN} repeat(${terms.length}, ${COMPONENT_COLUMN})`;

  const replace = (id: string, change: Partial<MetricDimension>) =>
    setDimensions(
      dimensions.map((item) =>
        item.id === id ? { ...item, ...change } : item,
      ),
    );
  const setMember = (
    dimension: MetricDimension,
    termId: string,
    member: Dimension | null,
  ) => {
    const { [termId]: _, ...others } = dimension.members;
    const members = member ? { ...others, [termId]: member.id } : others;
    if (Object.keys(members).length === 0) {
      setDimensions(dimensions.filter(({ id }) => id !== dimension.id));
    } else {
      replace(dimension.id, { auto: false, members });
    }
  };
  const handleFreeClick = (endpoint: Endpoint) => {
    const canConnect =
      selected != null &&
      selected.termId !== endpoint.termId &&
      selected.dimension.kind === endpoint.dimension.kind;
    if (!canConnect) {
      setSelected(
        selected?.dimension.id === endpoint.dimension.id ? null : endpoint,
      );
      return;
    }
    setDimensions([
      ...dimensions,
      {
        id: `new-${Date.now()}`,
        name: selected.dimension.columns[0]?.column ?? selected.dimension.label,
        kind: selected.dimension.kind,
        members: {
          [selected.termId]: selected.dimension.id,
          [endpoint.termId]: endpoint.dimension.id,
        },
      },
    ]);
    setSelected(null);
  };

  /**
   * Drops the dragged column into a dimension, replacing that component's, or
   * into a new or empty one: there, every other component with exactly one
   * free column of the same kind joins it too.
   */
  const handleDrop = (dimension: MetricDimension | null, termId: string) => {
    if (dragging?.termId !== termId || dragging.from) {
      return;
    }
    const { dimension: column } = dragging;
    setDragging(null);
    setSelected(null);
    if (dimension && !isEmpty(dimension)) {
      setMember(dimension, termId, column);
      return;
    }
    const members: Record<string, string> = { [termId]: column.id };
    terms.forEach((term) => {
      const fits = term.dimensions.filter(
        ({ id, kind }) => kind === column.kind && !taken.has(id),
      );
      if (term.id !== termId && fits.length === 1) {
        members[term.id] = fits[0].id;
      }
    });
    if (dimension) {
      replace(dimension.id, { kind: column.kind, auto: false, members });
      return;
    }
    setDimensions([
      ...dimensions,
      {
        id: `new-${Date.now()}`,
        name: column.columns[0]?.column ?? column.label,
        kind: column.kind,
        members,
      },
    ]);
  };
  const handleAdd = () =>
    setDimensions([
      ...dimensions,
      {
        id: `new-${Date.now()}`,
        name: "",
        kind: terms[0]?.dimensions[0]?.kind ?? "string",
        members: {},
      },
    ]);

  // Every item gets its row, so cells line up across components: the header,
  // a label, the dimensions, the row a drop starts, a label, the rest.
  const firstDimensionRow = 3;
  const newRow = firstDimensionRow + dimensions.length;
  const dimensionRow = (dimension: MetricDimension, index: number) => (
    <DimensionRow
      key={dimension.id}
      row={firstDimensionRow + index}
      dimension={dimension}
      terms={terms}
      taken={taken}
      isEditing={editingId === dimension.id}
      onEdit={() => setEditingId(dimension.id)}
      onRename={(name) => {
        setEditingId(null);
        if (name.trim() || isEmpty(dimension)) {
          replace(dimension.id, { name: name.trim() });
        }
      }}
      onRemove={() =>
        setDimensions(dimensions.filter(({ id }) => id !== dimension.id))
      }
      onPick={(termId, member) => setMember(dimension, termId, member)}
      dragging={dragging}
      onDrop={(termId) => handleDrop(dimension, termId)}
      onDragStart={(termId, member) =>
        setDragging({ termId, dimension: member, from: dimension })
      }
      onDragEnd={() => setDragging(null)}
    />
  );

  return (
    <Box className={S.viewport}>
      <Box className={S.grid} style={{ gridTemplateColumns }}>
        <Box className={S.header} style={{ gridRow: 1, gridColumn: 1 }} />
        {terms.map((term, index) => (
          <Group
            key={term.id}
            className={S.header}
            style={{ gridRow: 1, gridColumn: index + 2 }}
            gap="sm"
            wrap="nowrap"
            align="flex-start"
          >
            <Icon
              name={term.type === "metric" ? "metric" : "ruler"}
              c={term.type === "metric" ? "text-brand" : "core-summarize"}
              mt={3}
              flex="none"
            />
            <Text fw="bold" lh="1.25rem" lineClamp={2} title={term.name}>
              {term.name}
            </Text>
          </Group>
        ))}

        <SectionLabel row={2}>Dimensions of this metric</SectionLabel>
        {dimensions.map(dimensionRow)}
        {dragging &&
          terms.map((term, index) => (
            <DropCell
              key={term.id}
              row={newRow}
              column={index + 2}
              canDrop={dragging.termId === term.id && !dragging.from}
              onDrop={() => handleDrop(null, term.id)}
            >
              <Box className={S.cell} data-empty />
            </DropCell>
          ))}

        <Box style={{ gridRow: newRow + 1, gridColumn: 1 }}>
          <UnstyledButton className={S.add} onClick={handleAdd}>
            <Icon name="add" size={14} />
            Add
          </UnstyledButton>
        </Box>

        <Text
          className={S.freeLabel}
          size="sm"
          fw="bold"
          c="text-secondary"
          style={{ gridRow: newRow + 2, gridColumn: 1 }}
        >
          Not in this metric
        </Text>
        {terms.map((term, index) => (
          <DropCell
            key={term.id}
            row={newRow + 2}
            column={index + 2}
            className={S.dropZone}
            canDrop={dragging?.termId === term.id && dragging.from != null}
            onDrop={() => {
              if (dragging?.from) {
                setMember(dragging.from, term.id, null);
              }
              setDragging(null);
            }}
          >
            {term.dimensions
              .filter(({ id }) => !taken.has(id))
              .map((dimension) => ({
                dimension,
                isUnmatchable: isUnmatchable(terms, term, dimension),
              }))
              .sort((a, b) => Number(a.isUnmatchable) - Number(b.isUnmatchable))
              .map(({ dimension, isUnmatchable }) => (
                <FreeColumn
                  key={dimension.id}
                  term={term}
                  terms={terms}
                  dimension={dimension}
                  isUnmatchable={isUnmatchable}
                  selected={selected}
                  taken={taken}
                  onClick={() =>
                    handleFreeClick({ termId: term.id, dimension })
                  }
                  onDragStart={() =>
                    setDragging({ termId: term.id, dimension })
                  }
                  onDragEnd={() => setDragging(null)}
                />
              ))}
          </DropCell>
        ))}
      </Box>
    </Box>
  );
}

function SectionLabel({ row, children }: { row: number; children: ReactNode }) {
  return (
    <Text
      className={S.section}
      size="sm"
      fw="bold"
      c="text-secondary"
      style={{ gridRow: row }}
    >
      {children}
    </Text>
  );
}

function DimensionRow({
  row,
  dimension,
  terms,
  taken,
  isEditing,
  onEdit,
  onRename,
  onRemove,
  onPick,
  dragging,
  onDrop,
  onDragStart,
  onDragEnd,
}: {
  dragging: Endpoint | null;
  onDrop: (termId: string) => void;
  onDragStart: (termId: string, member: Dimension) => void;
  onDragEnd: () => void;
  row: number;
  dimension: MetricDimension;
  terms: Term[];
  taken: Set<string>;
  isEditing: boolean;
  onEdit: () => void;
  onRename: (name: string) => void;
  onRemove: () => void;
  onPick: (termId: string, member: Dimension | null) => void;
}) {
  const missing = terms.filter(({ id }) => dimension.members[id] == null);

  return (
    <>
      <Box className={S.band} style={{ gridRow: row }} />
      <Box className={S.nameCell} style={{ gridRow: row, gridColumn: 1 }}>
        {!isEmpty(dimension) && (
          <Icon name={KIND_ICONS[dimension.kind]} c="text-secondary" />
        )}
        {isEditing ? (
          <TextInput
            flex={1}
            size="sm"
            aria-label="Dimension name"
            defaultValue={dimension.name}
            placeholder={NAME_PLACEHOLDER}
            autoFocus
            onFocus={(event) => event.currentTarget.select()}
            onBlur={(event) => onRename(event.currentTarget.value)}
            onKeyDown={(event) => {
              if (event.key === "Enter" || event.key === "Escape") {
                event.currentTarget.blur();
              }
            }}
          />
        ) : (
          <UnstyledButton miw={0} onClick={onEdit}>
            {dimension.name ? (
              <Text fw="bold" truncate>
                {dimension.name}
              </Text>
            ) : (
              <Text c="text-disabled" truncate>
                {NAME_PLACEHOLDER}
              </Text>
            )}
          </UnstyledButton>
        )}
        {missing.length > 0 && !isEmpty(dimension) && (
          <Tooltip
            label={`Not in ${missing.map(({ name }) => name).join(", ")}, so it only filters the components that have it`}
            multiline
            maw={260}
          >
            <Icon name="warning" size={14} c="feedback-warning" flex="none" />
          </Tooltip>
        )}
        <ActionIcon
          className={S.remove}
          ml="auto"
          variant="subtle"
          c="text-secondary"
          size="sm"
          aria-label={`Remove ${dimension.name || "dimension"}`}
          onClick={onRemove}
        >
          <Icon name="close" size={14} />
        </ActionIcon>
      </Box>
      {terms.map((term, index) => {
        const member = term.dimensions.find(
          ({ id }) => id === dimension.members[term.id],
        );
        return (
          <DropCell
            key={term.id}
            row={row}
            column={index + 2}
            canDrop={
              dragging?.termId === term.id &&
              !dragging.from &&
              (isEmpty(dimension) || dragging.dimension.kind === dimension.kind)
            }
            onDrop={() => onDrop(term.id)}
          >
            <ColumnPicker
              term={term}
              dimension={dimension}
              member={member}
              taken={taken}
              onPick={(picked) => onPick(term.id, picked)}
            >
              <UnstyledButton
                className={S.cell}
                data-empty={member == null}
                draggable={member != null}
                onDragStart={(event) => {
                  if (member) {
                    event.dataTransfer.effectAllowed = "move";
                    event.dataTransfer.setData("text/plain", member.id);
                    onDragStart(term.id, member);
                  }
                }}
                onDragEnd={onDragEnd}
              >
                {member && (
                  <Icon name={KIND_ICONS[member.kind]} c="text-secondary" />
                )}
                {member ? <ColumnName dimension={member} /> : null}
              </UnstyledButton>
            </ColumnPicker>
          </DropCell>
        );
      })}
    </>
  );
}

/** Tier 2 or 3: a column not in the metric, matchable or greyed out. */
function FreeColumn({
  term,
  terms,
  dimension,
  isUnmatchable,
  selected,
  taken,
  onClick,
  onDragStart,
  onDragEnd,
}: {
  term: Term;
  terms: Term[];
  dimension: Dimension;
  isUnmatchable: boolean;
  selected: Endpoint | null;
  taken: Set<string>;
  onClick: () => void;
  onDragStart: () => void;
  onDragEnd: () => void;
}) {
  if (isUnmatchable) {
    return (
      <Tooltip
        label={`No other component has a ${dimension.kind} column to match it with`}
      >
        <Box className={S.free} data-unmatchable="true">
          <Icon name={KIND_ICONS[dimension.kind]} />
          <ColumnName dimension={dimension} />
        </Box>
      </Tooltip>
    );
  }
  const isSelected = selected?.dimension.id === dimension.id;
  const isOther = selected != null && selected.termId !== term.id;
  const isCompatible = isOther && selected.dimension.kind === dimension.kind;
  const isSuggested =
    isCompatible &&
    namesakesOf(terms, term, dimension, taken).some(
      (namesake) => namesake.dimension.id === selected.dimension.id,
    );

  return (
    <UnstyledButton
      className={S.free}
      data-selected={isSelected}
      data-compatible={isCompatible}
      data-suggested={isSuggested}
      data-incompatible={isOther && !isCompatible}
      draggable
      onClick={onClick}
      onDragStart={(event) => {
        event.dataTransfer.effectAllowed = "move";
        event.dataTransfer.setData("text/plain", dimension.id);
        onDragStart();
      }}
      onDragEnd={onDragEnd}
    >
      <Icon name={KIND_ICONS[dimension.kind]} c="text-secondary" />
      <ColumnName dimension={dimension} />
    </UnstyledButton>
  );
}

/** A cell of the metric's dimensions a dragged column can land on. */
function DropCell({
  row,
  column,
  canDrop,
  onDrop,
  children,
  className = S.drop,
}: {
  className?: string;
  row: number;
  column: number;
  canDrop: boolean;
  onDrop: () => void;
  children: ReactNode;
}) {
  const [isOver, setIsOver] = useState(false);
  return (
    <Box
      className={className}
      style={{ gridColumn: column, gridRow: row, zIndex: 1 }}
      data-can-drop={canDrop}
      data-over={canDrop && isOver}
      onDragOver={(event) => {
        if (canDrop) {
          event.preventDefault();
          setIsOver(true);
        }
      }}
      onDragLeave={() => setIsOver(false)}
      onDrop={(event) => {
        event.preventDefault();
        setIsOver(false);
        onDrop();
      }}
    >
      {children}
    </Box>
  );
}

/** A column by its path: Account → Plan, with the foreign key muted. */
function ColumnName({ dimension }: { dimension: Dimension }) {
  const column = dimension.columns[0];
  return (
    <Text flex={1} truncate c="inherit">
      {column?.via && <span className={S.fk}>{column.via} → </span>}
      {column?.column ?? dimension.label}
    </Text>
  );
}

/** The component's columns, its own first, then each foreign key's under it. */
function ColumnPicker({
  term,
  dimension,
  member,
  taken,
  onPick,
  children,
}: {
  term: Term;
  dimension: MetricDimension;
  member: Dimension | undefined;
  taken: Set<string>;
  onPick: (member: Dimension | null) => void;
  children: ReactNode;
}) {
  const fits = (candidate: Dimension) =>
    candidate.kind === dimension.kind &&
    (candidate.id === member?.id || !taken.has(candidate.id));
  const own = term.dimensions.filter(({ columns }) => !columns[0]?.via);
  const fks = [
    ...new Set(term.dimensions.flatMap(({ columns }) => columns[0]?.via ?? [])),
  ];
  const [search, setSearch] = useState("");
  const query = search.trim().toLowerCase();
  const matches = (candidate: Dimension) =>
    (candidate.columns[0]?.column ?? candidate.label)
      .toLowerCase()
      .includes(query);
  const item = (candidate: Dimension) => (
    <Menu.Item
      key={candidate.id}
      disabled={!fits(candidate)}
      leftSection={<Icon name={KIND_ICONS[candidate.kind]} size={14} />}
      rightSection={
        candidate.id === member?.id && <Icon name="check" size={14} />
      }
      onClick={() => onPick(candidate)}
    >
      {candidate.columns[0]?.column ?? candidate.label}
    </Menu.Item>
  );
  const sections = [
    { title: term.name, items: own.filter(matches) },
    ...fks.map((fk) => ({
      title: fk,
      items: term.dimensions.filter(
        (candidate) => candidate.columns[0]?.via === fk && matches(candidate),
      ),
    })),
  ].filter(({ items }) => items.length > 0);

  return (
    <Menu
      position="bottom-start"
      shadow="md"
      width={280}
      withInitialFocusPlaceholder={false}
      onClose={() => setSearch("")}
    >
      <Menu.Target>{children}</Menu.Target>
      <Menu.Dropdown mah={400} p={0} style={{ overflowY: "auto" }}>
        <Box
          pos="sticky"
          top={0}
          bg="background_page-primary"
          style={{
            zIndex: 1,
            borderBottom: "1px solid var(--mb-color-border-neutral)",
          }}
        >
          <ListSearchField
            autoFocus
            data-autofocus
            p="sm"
            placeholder="Find..."
            value={search}
            onChange={(event) => setSearch(event.target.value)}
            onResetClick={() => setSearch("")}
            onKeyDown={(event) => event.stopPropagation()}
          />
        </Box>
        {sections.map(({ title, items }, index) => (
          <Box
            key={title}
            p="sm"
            style={
              index > 0
                ? { borderTop: "1px solid var(--mb-color-border-neutral)" }
                : undefined
            }
          >
            <Text fz="md" fw="bold" c="text-secondary" px="sm" py="xs">
              {title}
            </Text>
            {items.map(item)}
          </Box>
        ))}
        {sections.length === 0 && (
          <Text c="text-secondary" p="md">
            No matching columns
          </Text>
        )}
        {member && (
          <Box
            p="sm"
            style={{ borderTop: "1px solid var(--mb-color-border-neutral)" }}
          >
            <Menu.Item
              leftSection={<Icon name="close" size={14} />}
              onClick={() => onPick(null)}
            >
              {`Remove from ${dimension.name}`}
            </Menu.Item>
          </Box>
        )}
      </Menu.Dropdown>
    </Menu>
  );
}
