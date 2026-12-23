import { type ReactNode, useLayoutEffect, useRef, useState } from "react";

import {
  ActionIcon,
  Badge,
  Box,
  Button,
  Group,
  Icon,
  Menu,
  Stack,
  Text,
  TextInput,
  Title,
  Tooltip,
  UnstyledButton,
} from "metabase/ui";

import type { Dimension } from "../explorer_v3/dimensions";
import { KIND_ICONS } from "../extended_mapping/KindIcon";

import S from "./V4AlienSpaceship.module.css";
import {
  type MetricDimension,
  type SideBySideExample,
  type Term,
  autoMatches,
  isUnmatchable,
  namesakesOf,
} from "./data";

type Line = { id: string; hubId: string; d: string };
type NewDimension = Omit<MetricDimension, "id">;
type OnPick = (
  dimension: MetricDimension,
  termId: string,
  member: Dimension | null,
) => void;

const LINE_BEND = 0.5;

const lineState = (activeId: string | null, hubId: string) => {
  if (activeId == null) {
    return undefined;
  }
  return activeId === hubId ? "focused" : "dimmed";
};

/**
 * The metric's dimensions in the middle, its components on either side: top
 * of the division left, bottom right. Each component connects only to the
 * middle. Inside a component, its columns come in three tiers: matched,
 * matchable, and with nothing to match.
 */
export function V4AlienSpaceship({ example }: { example: SideBySideExample }) {
  const terms = example.terms;
  const [dimensions, setDimensions] = useState(() => autoMatches(terms));
  const [focusedId, setFocusedId] = useState<string | null>(null);
  const [hoveredId, setHoveredId] = useState<string | null>(null);
  const [editingId, setEditingId] = useState<string | null>(null);
  const activeId = hoveredId ?? focusedId;
  const top = terms.filter(({ side }) => side === "top");
  const bottom = terms.filter(({ side }) => side === "bottom");
  const lines = useLines(dimensions);
  const taken = new Set(
    dimensions.flatMap(({ members }) => Object.values(members)),
  );

  const setMember: OnPick = (dimension, termId, member) => {
    const { [termId]: _, ...others } = dimension.members;
    const isFirst = Object.keys(others).length === 0;
    setDimensions(
      dimensions.map((item) =>
        item.id === dimension.id
          ? {
              ...item,
              auto: false,
              members: member ? { ...others, [termId]: member.id } : others,
              kind: member && isFirst ? member.kind : item.kind,
            }
          : item,
      ),
    );
  };
  const addDimension = (dimension: NewDimension, edit = false) => {
    const id = `new-${Date.now()}`;
    setDimensions([...dimensions, { ...dimension, id }]);
    setFocusedId(id);
    if (edit) {
      setEditingId(id);
    }
  };

  const componentColumn = (side: Term[], align: "left" | "right") => (
    <Stack gap="md">
      {side.map((term) => (
        <ComponentCard
          key={term.id}
          term={term}
          terms={terms}
          align={align}
          dimensions={dimensions}
          taken={taken}
          activeId={activeId}
          onHover={setHoveredId}
          onFocus={setFocusedId}
          onPick={setMember}
          onAdd={addDimension}
        />
      ))}
    </Stack>
  );

  return (
    <Box className={S.viewport}>
      <Box className={S.content} data-spaceship-root>
        <svg className={S.lines} aria-hidden="true">
          {lines.map((line) => (
            <path
              key={line.id}
              d={line.d}
              className={S.line}
              data-state={lineState(activeId, line.hubId)}
            />
          ))}
        </svg>
        {componentColumn(top, "left")}
        <Stack gap="sm" className={S.hubColumn}>
          <Box className={S.hub}>
            <Group className={S.cardHeader} justify="space-between">
              <Title order={5}>Dimensions of this metric</Title>
              <Text size="sm" c="text-secondary">
                {dimensions.length}
              </Text>
            </Group>
            {dimensions.map((dimension) => (
              <HubRow
                key={dimension.id}
                dimension={dimension}
                terms={terms}
                isFocused={activeId === dimension.id}
                isEditing={editingId === dimension.id}
                onHover={setHoveredId}
                onFocus={() =>
                  setFocusedId(focusedId === dimension.id ? null : dimension.id)
                }
                onEdit={() => setEditingId(dimension.id)}
                onRename={(name) => {
                  setEditingId(null);
                  if (name.trim()) {
                    setDimensions(
                      dimensions.map((item) =>
                        item.id === dimension.id
                          ? { ...item, name: name.trim() }
                          : item,
                      ),
                    );
                  }
                }}
                onRemove={() =>
                  setDimensions(
                    dimensions.filter(({ id }) => id !== dimension.id),
                  )
                }
              />
            ))}
            {dimensions.length === 0 && (
              <Text size="sm" c="text-secondary" p="md">
                No column matches by itself. Match one from the components.
              </Text>
            )}
          </Box>
          <Button
            variant="subtle"
            leftSection={<Icon name="add" />}
            onClick={() =>
              addDimension(
                { name: "New dimension", kind: "string", members: {} },
                true,
              )
            }
          >
            Add dimension
          </Button>
        </Stack>
        {componentColumn(bottom, "right")}
      </Box>
    </Box>
  );
}

/** One path from each component's row to the metric dimension it feeds, redrawn after layout. */
function useLines(dimensions: MetricDimension[]) {
  const [lines, setLines] = useState<Line[]>([]);
  const signature = useRef("");

  useLayoutEffect(() => {
    const root = document.querySelector<HTMLElement>("[data-spaceship-root]");
    if (!root) {
      return;
    }
    const measure = () => {
      const origin = root.getBoundingClientRect();
      const next = dimensions.flatMap((dimension) => {
        const hub = root.querySelector(`[data-hub="${dimension.id}"]`);
        if (!hub) {
          return [];
        }
        const hubRect = hub.getBoundingClientRect();
        const hubY = hubRect.top + hubRect.height / 2 - origin.top;
        return Object.keys(dimension.members).flatMap((termId) => {
          const row = root.querySelector<HTMLElement>(
            `[data-term="${termId}"][data-row="${dimension.id}"]`,
          );
          if (!row) {
            return [];
          }
          const rect = row.getBoundingClientRect();
          const y = rect.top + rect.height / 2 - origin.top;
          const isLeft = row.dataset.align === "left";
          const x1 = (isLeft ? rect.right : hubRect.right) - origin.left;
          const x2 = (isLeft ? hubRect.left : rect.left) - origin.left;
          const [y1, y2] = isLeft ? [y, hubY] : [hubY, y];
          const bend = (x2 - x1) * LINE_BEND;
          return [
            {
              id: `${dimension.id}:${termId}`,
              hubId: dimension.id,
              d: `M ${x1} ${y1} C ${x1 + bend} ${y1}, ${x2 - bend} ${y2}, ${x2} ${y2}`,
            },
          ];
        });
      });
      const nextSignature = JSON.stringify(next);
      if (nextSignature !== signature.current) {
        signature.current = nextSignature;
        setLines(next);
      }
    };
    measure();
    const observer = new ResizeObserver(measure);
    observer.observe(root);
    return () => observer.disconnect();
  });

  return lines;
}

function HubRow({
  dimension,
  terms,
  isFocused,
  isEditing,
  onHover,
  onFocus,
  onEdit,
  onRename,
  onRemove,
}: {
  dimension: MetricDimension;
  terms: Term[];
  isFocused: boolean;
  isEditing: boolean;
  onHover: (id: string | null) => void;
  onFocus: () => void;
  onEdit: () => void;
  onRename: (name: string) => void;
  onRemove: () => void;
}) {
  const missing = terms.filter(({ id }) => dimension.members[id] == null);

  return (
    <Box
      className={S.hubRow}
      data-hub={dimension.id}
      data-focused={isFocused}
      onMouseEnter={() => onHover(dimension.id)}
      onMouseLeave={() => onHover(null)}
      onClick={onFocus}
    >
      <Icon name={KIND_ICONS[dimension.kind]} c="text-secondary" />
      {isEditing ? (
        <TextInput
          flex={1}
          size="sm"
          aria-label="Dimension name"
          defaultValue={dimension.name}
          autoFocus
          onClick={(event) => event.stopPropagation()}
          onFocus={(event) => event.currentTarget.select()}
          onBlur={(event) => onRename(event.currentTarget.value)}
          onKeyDown={(event) => {
            if (event.key === "Enter" || event.key === "Escape") {
              event.currentTarget.blur();
            }
          }}
        />
      ) : (
        <Text flex={1} truncate fw="bold" onDoubleClick={onEdit}>
          {dimension.name}
        </Text>
      )}
      {dimension.auto && (
        <Tooltip label="Matched by itself: the same column in every component">
          <Badge variant="light" color="brand" flex="none">
            Auto
          </Badge>
        </Tooltip>
      )}
      {missing.length > 0 && (
        <Tooltip
          label={`Not in ${missing.map(({ name }) => name).join(", ")}: it only filters the components that have it`}
          multiline
          maw={260}
        >
          <Group gap={4} wrap="nowrap" flex="none">
            <Icon name="warning" size={12} c="feedback-warning" />
            <Text size="sm" c="text-secondary">
              {terms.length - missing.length}/{terms.length}
            </Text>
          </Group>
        </Tooltip>
      )}
      <ActionIcon
        variant="subtle"
        c="text-secondary"
        size="sm"
        aria-label={`Rename ${dimension.name}`}
        onClick={(event) => {
          event.stopPropagation();
          onEdit();
        }}
      >
        <Icon name="pencil" size={14} />
      </ActionIcon>
      <ActionIcon
        variant="subtle"
        c="text-secondary"
        size="sm"
        aria-label={`Remove ${dimension.name}`}
        onClick={(event) => {
          event.stopPropagation();
          onRemove();
        }}
      >
        <Icon name="close" size={14} />
      </ActionIcon>
    </Box>
  );
}

function ComponentCard({
  term,
  terms,
  align,
  dimensions,
  taken,
  activeId,
  onHover,
  onFocus,
  onPick,
  onAdd,
}: {
  term: Term;
  terms: Term[];
  align: "left" | "right";
  dimensions: MetricDimension[];
  taken: Set<string>;
  activeId: string | null;
  onHover: (id: string | null) => void;
  onFocus: (id: string) => void;
  onPick: OnPick;
  onAdd: (dimension: NewDimension) => void;
}) {
  const [isExpanded, setIsExpanded] = useState(false);
  const table = term.dimensions[0]?.columns[0]?.table;
  const free = term.dimensions.filter(({ id }) => !taken.has(id));
  const unmatchable = free.filter((dimension) =>
    isUnmatchable(terms, term, dimension),
  );
  const matchable = free.filter(
    (dimension) => !unmatchable.includes(dimension),
  );
  // Columns other components have too: shown before the rest.
  const shared = matchable.filter(
    (dimension) => namesakesOf(terms, term, dimension, taken).length > 0,
  );
  const others = matchable.filter((dimension) => !shared.includes(dimension));
  const hiddenCount = others.length + unmatchable.length;
  const active = dimensions.find(({ id }) => id === activeId);
  const matchableRow = (dimension: Dimension) => (
    <MatchableRow
      key={dimension.id}
      term={term}
      terms={terms}
      dimension={dimension}
      dimensions={dimensions}
      taken={taken}
      active={active}
      onPick={onPick}
      onAdd={onAdd}
    />
  );

  return (
    <Box className={S.card}>
      <Group className={S.cardHeader} gap="sm" wrap="nowrap" align="flex-start">
        <Icon
          name={term.type === "metric" ? "metric" : "ruler"}
          c="text-brand"
          mt={3}
          flex="none"
        />
        <Box miw={0}>
          <Text fw="bold" lh="1.25rem">
            {term.name}
          </Text>
          {table && (
            <Text size="sm" c="text-secondary">
              {table}
            </Text>
          )}
        </Box>
      </Group>
      {dimensions.map((dimension) => {
        const member = term.dimensions.find(
          ({ id }) => id === dimension.members[term.id],
        );
        return (
          <ColumnPicker
            key={dimension.id}
            term={term}
            dimension={dimension}
            member={member}
            taken={taken}
            onPick={(picked) => onPick(dimension, term.id, picked)}
          >
            <UnstyledButton
              className={S.row}
              data-term={term.id}
              data-row={dimension.id}
              data-align={align}
              data-focused={activeId === dimension.id}
              data-dimmed={activeId != null && activeId !== dimension.id}
              data-empty={member == null}
              onMouseEnter={() => onHover(dimension.id)}
              onMouseLeave={() => onHover(null)}
              onClick={() => onFocus(dimension.id)}
            >
              {member ? (
                <>
                  <Icon name={KIND_ICONS[member.kind]} c="text-secondary" />
                  <ColumnName dimension={member} />
                </>
              ) : (
                <>
                  <Icon name="add" c="text-secondary" />
                  <Text size="sm" c="text-secondary" flex={1} truncate>
                    {`Pick its ${dimension.name.toLowerCase()}`}
                  </Text>
                </>
              )}
              <Icon name="chevrondown" size={12} c="text-secondary" />
            </UnstyledButton>
          </ColumnPicker>
        );
      })}
      {free.length > 0 && (
        <Box className={S.unmatched}>
          <Text size="xs" fw="bold" c="text-secondary" px="md" pt="sm" pb={4}>
            Not in the metric
          </Text>
          {shared.map(matchableRow)}
          {isExpanded && others.map(matchableRow)}
          {isExpanded &&
            unmatchable.map((dimension) => (
              <Tooltip
                key={dimension.id}
                label={`No other component has a ${dimension.kind} column to match it with`}
                position={align === "left" ? "left" : "right"}
              >
                <Box className={S.row} data-unmatchable>
                  <Icon name={KIND_ICONS[dimension.kind]} />
                  <ColumnName dimension={dimension} />
                </Box>
              </Tooltip>
            ))}
          {hiddenCount > 0 && (
            <UnstyledButton
              className={S.more}
              onClick={() => setIsExpanded(!isExpanded)}
            >
              <Text size="sm" c="text-brand">
                {isExpanded ? "Show less" : `${hiddenCount} more columns`}
              </Text>
            </UnstyledButton>
          )}
        </Box>
      )}
    </Box>
  );
}

/** Tier 2: a column other components have a match for. Add it to a dimension, or start one. */
function MatchableRow({
  term,
  terms,
  dimension,
  dimensions,
  taken,
  active,
  onPick,
  onAdd,
}: {
  term: Term;
  terms: Term[];
  dimension: Dimension;
  dimensions: MetricDimension[];
  taken: Set<string>;
  active: MetricDimension | undefined;
  onPick: OnPick;
  onAdd: (dimension: NewDimension) => void;
}) {
  const namesakes = namesakesOf(terms, term, dimension, taken);
  const targets = dimensions.filter(({ kind }) => kind === dimension.kind);
  const name = dimension.columns[0]?.column ?? dimension.label;

  return (
    <Menu position="bottom-start" shadow="md" width={280}>
      <Menu.Target>
        <UnstyledButton
          className={S.row}
          data-compatible={active?.kind === dimension.kind}
        >
          <Icon name={KIND_ICONS[dimension.kind]} c="text-secondary" />
          <ColumnName dimension={dimension} />
          {namesakes.length > 0 && (
            <Tooltip
              label={`Also in ${namesakes.map(({ term }) => term.name).join(", ")}`}
              multiline
              maw={260}
            >
              <Text size="xs" c="text-secondary" flex="none">
                {`In ${namesakes.length + 1} of ${terms.length}`}
              </Text>
            </Tooltip>
          )}
          <Icon name="add" size={12} c="text-secondary" />
        </UnstyledButton>
      </Menu.Target>
      <Menu.Dropdown>
        {targets.length > 0 && <Menu.Label>Add to a dimension</Menu.Label>}
        {targets.map((target) => (
          <Menu.Item
            key={target.id}
            leftSection={<Icon name={KIND_ICONS[target.kind]} size={14} />}
            onClick={() => onPick(target, term.id, dimension)}
          >
            {target.members[term.id] ? `Use for ${target.name}` : target.name}
          </Menu.Item>
        ))}
        {targets.length > 0 && <Menu.Divider />}
        <Menu.Item
          leftSection={<Icon name="add" size={14} />}
          onClick={() =>
            onAdd({
              name,
              kind: dimension.kind,
              members: Object.fromEntries(
                [{ term, dimension }, ...namesakes].map((side) => [
                  side.term.id,
                  side.dimension.id,
                ]),
              ),
            })
          }
        >
          {namesakes.length > 0
            ? `New dimension, matched in ${namesakes.length + 1} components`
            : "New dimension"}
        </Menu.Item>
      </Menu.Dropdown>
    </Menu>
  );
}

/** A column by its path: Account → Plan, with the foreign key it's reached through muted. */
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
  const hasMembers = Object.keys(dimension.members).length > 0;
  const fits = (candidate: Dimension) =>
    (!hasMembers || candidate.kind === dimension.kind) &&
    (candidate.id === member?.id || !taken.has(candidate.id));
  const own = term.dimensions.filter(({ columns }) => !columns[0]?.via);
  const fks = [
    ...new Set(term.dimensions.flatMap(({ columns }) => columns[0]?.via ?? [])),
  ];
  const item = (candidate: Dimension, indent: boolean) => (
    <Menu.Item
      key={candidate.id}
      pl={indent ? "xl" : undefined}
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

  return (
    <Menu position="bottom-start" shadow="md" width={260}>
      <Menu.Target>{children}</Menu.Target>
      <Menu.Dropdown mah={360} style={{ overflowY: "auto" }}>
        <Menu.Label>{`${dimension.name} in ${term.name}`}</Menu.Label>
        {own.map((candidate) => item(candidate, false))}
        {fks.map((fk) => (
          <Box key={fk}>
            <Menu.Label>
              <Group gap={6}>
                <Icon name="connections" size={12} />
                {fk}
              </Group>
            </Menu.Label>
            {term.dimensions
              .filter(({ columns }) => columns[0]?.via === fk)
              .map((candidate) => item(candidate, true))}
          </Box>
        ))}
        {member && (
          <>
            <Menu.Divider />
            <Menu.Item
              leftSection={<Icon name="close" size={14} />}
              onClick={() => onPick(null)}
            >
              {`Not in ${term.name}`}
            </Menu.Item>
          </>
        )}
      </Menu.Dropdown>
    </Menu>
  );
}
