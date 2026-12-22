import {
  type CSSProperties,
  type ReactNode,
  type UIEvent,
  type WheelEvent,
  useLayoutEffect,
  useRef,
  useState,
} from "react";

import { ConfirmModal } from "metabase/common/components/ConfirmModal";
import { ListSearchField } from "metabase/common/components/ListSearchField";
import { useConfirmRouteLeaveModal } from "metabase/common/hooks/use-confirm-route-leave-modal";
import {
  isV6OrLater,
  useDefinitionVariant,
  useIsReadOnly,
} from "metabase/common/metrics/definition-prototype";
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

import S from "./V5SideBySide.module.css";
import {
  type MetricDimension,
  type SideBySideExample,
  type Term,
  autoMatches,
  isEmptyDimension as isEmpty,
  isUnmatchable,
  namesakesOf,
  withTimeDimension,
} from "./data";
import { useDefaultDimension } from "./savedMappings";

type Endpoint = {
  termId: string;
  dimension: Dimension;
  /** The metric's dimension it's dragged out of. */
  from?: MetricDimension;
};

const COMPONENT_MIN_WIDTH = "14rem";
const COLUMN_GAP = "1rem";
/** Rows are sized up front, so the names on the left line up with the cells. */
const SECTION_ROW = "2.75rem";
const DIMENSION_ROW = "3.25rem";
/** Past this share of the card, the metric's dimensions scroll by themselves. */
const MAX_TOP_SHARE = 2 / 3;
const NAME_PLACEHOLDER = "Name this dimension";

/** What a dimension is called after its first column, without the foreign key. */
const columnNameOf = ({ columns, label }: Dimension) =>
  columns[0]?.column ?? label;

/**
 * Components side by side, the metric's dimensions as rows across them: one
 * row per dimension, a cell per component. Below, each component's columns
 * not in the metric: click one, then its match in another component.
 */
export function V5SideBySide({
  example,
  mapping,
  saved,
  cardId,
  isFullHeight = false,
}: {
  /** The saved metric shown, whose default dimension the rows star. */
  cardId?: string;
  /** As tall as its rows, for a page that scrolls, instead of scrolling itself. */
  isFullHeight?: boolean;
  example: Pick<SideBySideExample, "terms">;
  /** A new metric's dimensions, kept by its page, which also guards Save. */
  mapping?: {
    dimensions: MetricDimension[];
    onChange: (dimensions: MetricDimension[]) => void;
  };
  /** A saved metric's dimensions to start from, told of every change. */
  saved?: {
    dimensions: MetricDimension[];
    onChange: (dimensions: MetricDimension[]) => void;
  };
}) {
  const terms = example.terms;
  const isReadOnly = useIsReadOnly();
  const [ownDimensions, setOwnDimensions] = useState(
    () => saved?.dimensions ?? withTimeDimension(terms, autoMatches(terms)),
  );
  const allDimensions = mapping?.dimensions ?? ownDimensions;
  const setDimensions = (dimensions: MetricDimension[]) => {
    if (mapping) {
      mapping.onChange(dimensions);
      return;
    }
    setOwnDimensions(dimensions);
    saved?.onChange(dimensions);
  };
  // A non-admin sees the metric's dimensions only, without the empty rows.
  const dimensions = isReadOnly
    ? allDimensions.filter((dimension) => !isEmpty(dimension))
    : allDimensions;
  const [defaultId, setDefaultId] = useDefaultDimension(
    cardId ?? "",
    allDimensions,
  );
  const [selected, setSelected] = useState<Endpoint | null>(null);
  const [editingId, setEditingId] = useState<string | null>(null);
  const [dragging, setDragging] = useState<Endpoint | null>(null);
  const [movingId, setMovingId] = useState<string | null>(null);
  /** Where the row being moved lands: before the row at this index. */
  const [dropIndex, setDropIndex] = useState<number | null>(null);
  const movingIndex = dimensions.findIndex(({ id }) => id === movingId);
  const isNoOpDrop = dropIndex === movingIndex || dropIndex === movingIndex + 1;
  const lineIndex = isNoOpDrop ? null : dropIndex;
  const hasEmptyRow = dimensions.some(isEmpty);
  // Iteration 6: leaving with unnamed or partly mapped dimensions discards them.
  const isV6 = isV6OrLater(useDefinitionVariant());
  const hasInvalidRows = dimensions.some(
    (dimension) =>
      !isEmpty(dimension) &&
      (!dimension.name.trim() ||
        terms.some(({ id }) => dimension.members[id] == null)),
  );
  const leaveModal = useConfirmRouteLeaveModal({
    isEnabled: isV6 && !isReadOnly && !mapping && hasInvalidRows,
  });
  const showNewRow = dragging != null && !hasEmptyRow;
  const taken = new Set(
    dimensions.flatMap(({ members }) => Object.values(members)),
  );
  // Nothing left out: hide the section, except as a drop target while dragging.
  const showBottom =
    !isReadOnly &&
    (dragging?.from != null ||
      terms.some((term) => term.dimensions.some(({ id }) => !taken.has(id))));
  const componentsWidth = `max(100%, calc(${terms.length} * (${COMPONENT_MIN_WIDTH} + ${COLUMN_GAP}) - ${COLUMN_GAP}))`;
  const componentsStyle = {
    gridTemplateColumns: `repeat(${terms.length}, minmax(0, 1fr))`,
    width: componentsWidth,
  };
  const rowsStyle = {
    gridTemplateRows: SECTION_ROW,
    gridAutoRows: DIMENSION_ROW,
  };

  // The components scroll sideways together, by the one scrollbar at the bottom.
  const headerRef = useRef<HTMLDivElement>(null);
  const topRef = useRef<HTMLDivElement>(null);
  const bottomRef = useRef<HTMLDivElement>(null);
  const scrollbarRef = useRef<HTMLDivElement>(null);
  const handleScrollbarScroll = (event: UIEvent<HTMLDivElement>) => {
    const { scrollLeft } = event.currentTarget;
    [headerRef, topRef, bottomRef].forEach((ref) => {
      if (ref.current) {
        ref.current.scrollLeft = scrollLeft;
      }
    });
  };
  const handleWheel = (event: WheelEvent) => {
    if (event.deltaX !== 0 && scrollbarRef.current) {
      scrollbarRef.current.scrollLeft += event.deltaX;
    }
  };

  // Split in two only when the metric's dimensions push the rest out of view.
  const bodyRef = useRef<HTMLDivElement>(null);
  const topContentRef = useRef<HTMLDivElement>(null);
  const [isSplit, setIsSplit] = useState(false);
  useLayoutEffect(() => {
    const body = bodyRef.current;
    const topContent = topContentRef.current;
    if (!body || !topContent) {
      return;
    }
    const update = () =>
      setIsSplit(topContent.offsetHeight > body.clientHeight * MAX_TOP_SHARE);
    const observer = new ResizeObserver(update);
    observer.observe(body);
    observer.observe(topContent);
    update();
    return () => observer.disconnect();
  }, []);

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
      // The row's first column sets its type.
      const isOnlyColumn = member != null && Object.keys(others).length === 0;
      const kind = isOnlyColumn ? member.kind : dimension.kind;
      // An unnamed row is named after its first column, until the author types a name.
      const previous = terms
        .find(({ id }) => id === termId)
        ?.dimensions.find(({ id }) => id === dimension.members[termId]);
      const isNameAutomatic =
        !dimension.name.trim() ||
        (isOnlyColumn &&
          previous != null &&
          dimension.name === columnNameOf(previous));
      const name =
        member && isNameAutomatic ? columnNameOf(member) : dimension.name;
      replace(dimension.id, { name, kind, auto: false, members });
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
        name: columnNameOf(selected.dimension),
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
      replace(dimension.id, {
        name: dimension.name.trim() ? dimension.name : columnNameOf(column),
        kind: column.kind,
        auto: false,
        members,
      });
      return;
    }
    setDimensions([
      ...dimensions,
      {
        id: `new-${Date.now()}`,
        name: columnNameOf(column),
        kind: column.kind,
        members,
      },
    ]);
  };
  const handleMoveDrop = () => {
    const moving = dimensions[movingIndex];
    if (moving && dropIndex != null && !isNoOpDrop) {
      const rest = dimensions.filter(({ id }) => id !== movingId);
      rest.splice(
        dropIndex > movingIndex ? dropIndex - 1 : dropIndex,
        0,
        moving,
      );
      setDimensions(rest);
    }
    setMovingId(null);
    setDropIndex(null);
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

  // Every item gets its row, so cells line up across components: a label,
  // the dimensions, the row a drop starts, the Add button.
  const firstDimensionRow = 2;
  const newRow = firstDimensionRow + dimensions.length;
  const dimensionRow = (
    part: "name" | "cells",
    dimension: MetricDimension,
    index: number,
  ) => (
    <DimensionRow
      key={dimension.id}
      part={part}
      row={firstDimensionRow + index}
      dimension={dimension}
      terms={terms}
      taken={taken}
      mustBeFullyMapped={mapping != null || saved != null}
      isEditing={editingId === dimension.id}
      onEdit={() => setEditingId(dimension.id)}
      onRename={(name) => {
        setEditingId(null);
        if (name.trim() || isEmpty(dimension)) {
          replace(dimension.id, {
            name: name.trim(),
            auto: dimension.auto && name.trim() === dimension.name,
          });
        }
      }}
      isDefault={cardId != null && defaultId === dimension.id}
      onToggleDefault={
        cardId != null && !isEmpty(dimension)
          ? () => setDefaultId(defaultId === dimension.id ? "" : dimension.id)
          : undefined
      }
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
      isMoving={movingId === dimension.id}
      onMoveStart={() => setMovingId(dimension.id)}
      dropEdge={
        lineIndex === index
          ? "before"
          : lineIndex === index + 1 && index === dimensions.length - 1
            ? "after"
            : null
      }
      onMoveOver={(isAfter) => setDropIndex(index + (isAfter ? 1 : 0))}
      onMoveDrop={handleMoveDrop}
      onMoveEnd={() => {
        setMovingId(null);
        setDropIndex(null);
      }}
    />
  );

  return (
    <Box
      className={S.root}
      data-full-height={isFullHeight}
      onWheel={handleWheel}
    >
      <ConfirmModal
        opened={leaveModal.opened}
        title="Some dimensions aren't fully mapped"
        message="Some dimension mappings are incomplete or not valid. If you leave this page, they'll be discarded."
        confirmButtonText="Discard changes"
        closeButtonText="Stay on this page"
        confirmButtonProps={{ color: "danger" }}
        onConfirm={leaveModal.confirm}
        onClose={leaveModal.close}
      />
      <Box className={`${S.row} ${S.headerRow}`}>
        <Box className={S.left} />
        <Box ref={headerRef} className={S.components}>
          <Box className={S.grid} style={componentsStyle}>
            {terms.map((term) => (
              <Group
                key={term.id}
                className={S.header}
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
          </Box>
        </Box>
      </Box>

      <Box
        ref={bodyRef}
        className={S.body}
        data-split={isSplit && showBottom && !isFullHeight}
      >
        <Box className={S.top}>
          <Box ref={topContentRef} className={S.row}>
            <Box className={`${S.grid} ${S.left}`} style={rowsStyle}>
              <Text
                className={S.section}
                size="sm"
                fw="bold"
                c="text-secondary"
                style={{ gridRow: 1 }}
              >
                Dimensions of this metric
              </Text>
              {dimensions.map((dimension, index) =>
                dimensionRow("name", dimension, index),
              )}
              {!isReadOnly && (
                <Box style={{ gridRow: showNewRow ? newRow + 1 : newRow }}>
                  <UnstyledButton className={S.add} onClick={handleAdd}>
                    <Icon name="add" size={14} />
                    Add
                  </UnstyledButton>
                </Box>
              )}
            </Box>
            <Box ref={topRef} className={S.components}>
              <Box
                className={S.grid}
                style={{ ...componentsStyle, ...rowsStyle }}
              >
                {dimensions.map((dimension, index) =>
                  dimensionRow("cells", dimension, index),
                )}
                {showNewRow &&
                  terms.map((term, index) => (
                    <DropCell
                      key={term.id}
                      row={newRow}
                      column={index + 1}
                      canDrop={dragging.termId === term.id && !dragging.from}
                      onDrop={() => handleDrop(null, term.id)}
                    >
                      <Box className={S.cell} data-empty />
                    </DropCell>
                  ))}
              </Box>
            </Box>
          </Box>
        </Box>

        {showBottom && (
          <Box className={S.bottom}>
            <Box className={S.row}>
              <Text
                className={`${S.left} ${S.freeLabel}`}
                size="sm"
                fw="bold"
                c="text-secondary"
              >
                Not in this metric
              </Text>
              <Box ref={bottomRef} className={S.components}>
                <Box className={S.grid} style={componentsStyle}>
                  {terms.map((term, index) => (
                    <DropCell
                      key={term.id}
                      row={1}
                      column={index + 1}
                      className={S.dropZone}
                      canDrop={
                        dragging?.termId === term.id && dragging.from != null
                      }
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
                        .sort(
                          (a, b) =>
                            Number(a.isUnmatchable) - Number(b.isUnmatchable),
                        )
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
            </Box>
          </Box>
        )}
      </Box>

      <Box className={`${S.row} ${S.scrollbarRow}`}>
        <Box className={S.left} />
        <Box
          ref={scrollbarRef}
          className={S.scrollbar}
          onScroll={handleScrollbarScroll}
        >
          <Box h={1} style={{ width: componentsWidth }} />
        </Box>
      </Box>
    </Box>
  );
}

function DimensionRow({
  part,
  row,
  dimension,
  terms,
  taken,
  mustBeFullyMapped,
  isEditing,
  onEdit,
  onRename,
  isDefault,
  onToggleDefault,
  onRemove,
  onPick,
  dragging,
  onDrop,
  onDragStart,
  onDragEnd,
  isMoving,
  onMoveStart,
  dropEdge,
  onMoveOver,
  onMoveDrop,
  onMoveEnd,
}: {
  isMoving: boolean;
  dropEdge: "before" | "after" | null;
  onMoveStart: () => void;
  onMoveOver: (isAfter: boolean) => void;
  onMoveDrop: () => void;
  onMoveEnd: () => void;
  /** The name, left of the components, or the cells, under them. */
  part: "name" | "cells";
  dragging: Endpoint | null;
  onDrop: (termId: string) => void;
  onDragStart: (termId: string, member: Dimension) => void;
  onDragEnd: () => void;
  row: number;
  dimension: MetricDimension;
  terms: Term[];
  taken: Set<string>;
  mustBeFullyMapped: boolean;
  isEditing: boolean;
  onEdit: () => void;
  onRename: (name: string) => void;
  isDefault: boolean;
  /** Absent where a row can't be the default, like a new metric's. */
  onToggleDefault?: () => void;
  onRemove: () => void;
  onPick: (termId: string, member: Dimension | null) => void;
}) {
  const missing = terms.filter(({ id }) => dimension.members[id] == null);
  const missingNames = missing.map(({ name }) => name).join(", ");
  const isReadOnly = useIsReadOnly();

  if (part === "name" && isReadOnly) {
    return (
      <Box className={S.nameCell} style={{ gridRow: row }}>
        <Icon
          name={KIND_ICONS[dimension.kind]}
          c="text-secondary"
          flex="none"
        />
        <Text fw="bold" truncate>
          {dimension.name}
        </Text>
        {isDefault && (
          <Tooltip label="Default dimension">
            <Icon name="pin" c="text-secondary" ml="auto" flex="none" />
          </Tooltip>
        )}
      </Box>
    );
  }

  if (part === "name") {
    return (
      <Box
        className={S.nameCell}
        style={{ gridRow: row }}
        data-moving={isMoving}
        data-drop={dropEdge}
        data-placeholder={!dimension.name}
        onDragOver={(event) => {
          if (
            event.dataTransfer.types.includes("application/x-dimension-row")
          ) {
            event.preventDefault();
            const rect = event.currentTarget.getBoundingClientRect();
            onMoveOver(event.clientY > rect.top + rect.height / 2);
          }
        }}
        onDrop={(event) => {
          event.preventDefault();
          onMoveDrop();
        }}
      >
        {dimension.name && (
          <Box
            className={S.handle}
            draggable
            onDragStart={(event) => {
              event.dataTransfer.effectAllowed = "move";
              event.dataTransfer.setData(
                "application/x-dimension-row",
                dimension.id,
              );
              const nameCell = event.currentTarget.parentElement;
              if (nameCell) {
                event.dataTransfer.setDragImage(nameCell, 12, 20);
              }
              onMoveStart();
            }}
            onDragEnd={onMoveEnd}
          >
            {!isEmpty(dimension) && (
              <Icon
                className={S.kindIcon}
                name={KIND_ICONS[dimension.kind]}
                c="text-secondary"
              />
            )}
            <Icon className={S.grabIcon} name="grabber" c="text-secondary" />
          </Box>
        )}
        {isEditing ? (
          <TextInput
            flex={1}
            size="sm"
            aria-label="Dimension name"
            classNames={{ input: S.nameInput }}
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
          <UnstyledButton
            className={S.nameButton}
            data-placeholder={!dimension.name}
            miw={0}
            onClick={onEdit}
          >
            {dimension.name ? (
              <Text fw="bold" truncate>
                {dimension.name}
              </Text>
            ) : (
              <Text c="text-disabled" style={{ whiteSpace: "nowrap" }}>
                {NAME_PLACEHOLDER}
              </Text>
            )}
          </UnstyledButton>
        )}
        {missing.length > 0 && !isEmpty(dimension) && (
          <Tooltip
            label={
              mustBeFullyMapped
                ? `Not mapped in ${missingNames}. Map it there, or remove the dimension.`
                : `Not in ${missingNames}, so it only filters the terms that have it`
            }
            multiline
            maw={260}
          >
            <Icon name="warning" size={14} c="feedback-warning" flex="none" />
          </Tooltip>
        )}
        {onToggleDefault && (
          <DefaultPinToggle isDefault={isDefault} onToggle={onToggleDefault} />
        )}
        <ActionIcon
          className={S.remove}
          ml={onToggleDefault ? "-0.5rem" : "auto"}
          variant="subtle"
          c="text-secondary"
          size="sm"
          style={ICON_16}
          aria-label={`Remove ${dimension.name || "dimension"}`}
          onClick={onRemove}
        >
          <Icon name="close" size={16} />
        </ActionIcon>
      </Box>
    );
  }

  return (
    <>
      <Box
        className={S.band}
        style={{ gridRow: row }}
        data-moving={isMoving}
        data-drop={dropEdge}
      />
      {terms.map((term, index) => {
        const member = term.dimensions.find(
          ({ id }) => id === dimension.members[term.id],
        );
        if (isReadOnly) {
          return (
            <Box
              key={term.id}
              className={S.cell}
              data-empty={member == null}
              data-readonly
              style={{ gridRow: row, gridColumn: index + 1, zIndex: 1 }}
            >
              {member && (
                <Icon name={KIND_ICONS[member.kind]} c="text-secondary" />
              )}
              {member ? <ColumnName dimension={member} /> : null}
            </Box>
          );
        }
        return (
          <DropCell
            key={term.id}
            row={row}
            column={index + 1}
            canDrop={
              dragging?.termId === term.id &&
              !dragging.from &&
              (isEmpty(dimension) || dragging.dimension.kind === dimension.kind)
            }
            onDrop={() => onDrop(term.id)}
          >
            <ColumnPicker
              term={term}
              terms={terms}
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
        label={`No other term has a ${dimension.kind} column to match it with`}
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
  terms,
  dimension,
  member,
  taken,
  onPick,
  children,
}: {
  term: Term;
  terms: Term[];
  dimension: MetricDimension;
  member: Dimension | undefined;
  taken: Set<string>;
  onPick: (member: Dimension | null) => void;
  children: ReactNode;
}) {
  // The other terms' columns set the row's type. Until there's one, any column
  // fits that another term has a match for, as under Not in this metric.
  const hasType = Object.keys(dimension.members).some((id) => id !== term.id);
  const fits = (candidate: Dimension) =>
    (hasType
      ? candidate.kind === dimension.kind
      : !isUnmatchable(terms, term, candidate)) &&
    (candidate.id === member?.id || !taken.has(candidate.id));
  const own = term.dimensions.filter(({ columns }) => !columns[0]?.via);
  const fks = [
    ...new Set(term.dimensions.flatMap(({ columns }) => columns[0]?.via ?? [])),
  ];
  const [search, setSearch] = useState("");
  const query = search.trim().toLowerCase();
  const matches = (candidate: Dimension) =>
    columnNameOf(candidate).toLowerCase().includes(query);
  const item = (candidate: Dimension) => (
    <Menu.Item
      key={candidate.id}
      disabled={!fits(candidate)}
      leftSection={<Icon name={KIND_ICONS[candidate.kind]} size={14} />}
      bg={
        candidate.id === member?.id ? "background_surface-selected" : undefined
      }
      onClick={() => onPick(candidate)}
    >
      {columnNameOf(candidate)}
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

// The sm ActionIcon shrinks its svg to 12px; keep these at 16px.
const ICON_16 = { "--mb-ai-icon-size": "16px" } as CSSProperties;

function DefaultPinToggle({
  isDefault,
  onToggle,
}: {
  isDefault: boolean;
  onToggle: () => void;
}) {
  const [isHovered, setIsHovered] = useState(false);
  const label = isDefault ? "Remove default" : "Set as default";
  return (
    <Tooltip label={label}>
      <ActionIcon
        className={isDefault ? undefined : S.remove}
        ml="auto"
        variant="subtle"
        c="text-secondary"
        size="sm"
        style={ICON_16}
        aria-label={label}
        onClick={onToggle}
        onMouseEnter={() => setIsHovered(true)}
        onMouseLeave={() => setIsHovered(false)}
      >
        <Icon name={isDefault && isHovered ? "unpin" : "pin"} size={16} />
      </ActionIcon>
    </Tooltip>
  );
}
