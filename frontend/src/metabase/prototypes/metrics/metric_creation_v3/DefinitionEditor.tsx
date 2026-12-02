import cx from "classnames";
import { useRef, useState } from "react";

import {
  Box,
  Button,
  Group,
  HoverCard,
  Icon,
  Menu,
  Popover,
  Stack,
  Text,
  TextInput,
  Tooltip,
} from "metabase/ui";

import type { PillActions } from "../explorer_v2/DefinitionEditor";
import S from "../explorer_v2/Explorer.module.css";
import { type BarItem, InlineSuggest, TokenBar } from "../explorer_v2/TokenBar";
import {
  type FormulaProblem,
  type FormulaToken,
  KEY_TO_OP,
  LOGIC_OPTIONS,
  type MetricDraft,
  OP_OPTIONS,
  endsOperand,
  findProblem,
  insertOp,
  insertOperand,
  newKey,
  search,
  toOp,
} from "../explorer_v3/formula";

type Editing = { key: string; part: string };

// Copied from explorer_v2/DefinitionEditor.tsx, so a pill is filtered the way
// "Filters by dimension" does it. Dropped: the row under the bar that filters
// the whole metric, and typing an aggregation in as a term.

/**
 * The definition of a metric: math over named measures and metrics in a
 * keyboard-first bar. A term's filters live inside its pill.
 */
export function DefinitionEditor({
  draft,
  onChange,
  measureItems,
  measureName,
  filtersForTerm,
  extraProblem,
  pillActions,
  segmentName,
  segmentFilter,
  canNameFilter,
  onNameFilter,
}: {
  draft: MetricDraft;
  onChange: (draft: MetricDraft) => void;
  /** The named measures and metrics a term can be. */
  measureItems: BarItem[];
  measureName: (id: string) => string;
  /** Suggestions for a filter on one term: its segments, then its dimensions. */
  filtersForTerm: (
    measureId: string,
    query: string,
    exclude: string[],
  ) => BarItem[];
  /** A problem with the filters, shown once the formula itself is fine. */
  extraProblem?: FormulaProblem | null;
  pillActions: PillActions;
  /** The segment's name, if the pill's filter is one. */
  segmentName: (filter: string) => string | undefined;
  /** What a segment filters, for its tooltip. */
  segmentFilter: (filter: string) => string | undefined;
  /** Whether a typed-out filter on this pill can be named as a segment. */
  canNameFilter: (measureId: string) => boolean;
  /** Saves the filter as a segment; returns what the pill then holds. */
  onNameFilter: (measureId: string, filter: string, name: string) => string;
}) {
  const { formula } = draft;
  const setFormula = (next: FormulaToken[]) =>
    onChange({ ...draft, formula: next });
  const filterLabel = (filter: string) => segmentName(filter) ?? filter;

  const formulaInput = useRef<HTMLInputElement>(null);
  const [filterHost, setFilterHost] = useState<string | null>(null);
  const [editing, setEditing] = useState<Editing | null>(null);
  // The typed-out filter just added to a pill: its naming popup opens itself.
  const [naming, setNaming] = useState<{ key: string; filter: string } | null>(
    null,
  );

  const found = findProblem(formula, measureName);
  // A term can be a metric too.
  const problem = found
    ? {
        ...found,
        message: found.message.replace(
          "Add a measure",
          "Add a measure or metric",
        ),
      }
    : (extraProblem ?? null);
  const searchTerms = (query: string) => search(measureItems, query);
  const hasProblem = (key: string) => problem?.keys.includes(key) ?? false;

  const isEditing = (key: string, part: string) =>
    editing?.key === key && editing.part === part;

  /** Done with a pill part: Enter, Tab, Escape or Backspace. */
  const finish = () => {
    setEditing(null);
    formulaInput.current?.focus();
  };

  /** Left a pill part by clicking elsewhere: keep focus where it went. */
  const cancel = (isEscape: boolean) =>
    isEscape ? finish() : setEditing(null);

  const updateTerm = (key: string, filters: (current: string[]) => string[]) =>
    setFormula(
      formula.map((token) =>
        token.key === key && token.kind === "term"
          ? { ...token, filters: filters(token.filters) }
          : token,
      ),
    );

  const replaceToken = (key: string, token: FormulaToken) =>
    setFormula(formula.map((t) => (t.key === key ? token : t)));

  const removeToken = (key: string) =>
    setFormula(formula.filter((t) => t.key !== key));

  /** Attaches the caret to the pill, to type a filter on its measure. */
  const startFilter = (key: string) => {
    setFilterHost(key);
    // After the menu or the chip let go of the focus.
    requestAnimationFrame(() => formulaInput.current?.focus());
  };

  const getFormulaItems = (query: string, caret: number): BarItem[] => {
    const host = formula.find((token) => token.key === filterHost);
    if (host?.kind === "term") {
      return filtersForTerm(host.measureId, query, host.filters);
    }
    const before = formula[caret - 1];
    const afterOperand = endsOperand(before);
    const depth = formula
      .slice(0, caret)
      .reduce(
        (acc, token) =>
          token.kind === "paren" ? acc + (token.side === "(" ? 1 : -1) : acc,
        0,
      );
    const isAllowed = (key: string) => {
      if (key === "(") {
        return true;
      }
      if (key === ")") {
        return depth > 0 && afterOperand;
      }
      return afterOperand || before?.kind === "op";
    };
    const logic = LOGIC_OPTIONS.map(
      ({ key, label, description }): BarItem => ({
        id: `logic:${key}`,
        label,
        description,
        aliases: [key],
        section: "Logic",
        sectionIcon: "function",
        disabled: !isAllowed(key),
      }),
    );
    // At the bottom: filter any measure in the formula, the one before the
    // caret first. Typing "filter" (or "|") finds them.
    const terms = formula.filter(
      (token): token is Extract<FormulaToken, { kind: "term" }> =>
        token.kind === "term",
    );
    const ordered =
      before?.kind === "term"
        ? [before, ...terms.filter((t) => t.key !== before.key)]
        : terms;
    const filterOptions = ordered.map(
      (term): BarItem => ({
        id: `filter-term:${term.key}`,
        label: `Filter ${measureName(term.measureId)}`,
        description:
          term.filters.length > 0
            ? `| ${term.filters.map(filterLabel).join(", ")}`
            : undefined,
        icon: "filter",
        aliases: ["|", "filter", "where"],
        section: "Filter",
        sectionIcon: "filter",
      }),
    );
    return [
      ...searchTerms(query),
      ...search(logic, query),
      ...search(filterOptions, query),
    ];
  };

  const handleFormulaChar = (char: string, caret: number): number | null => {
    const op = KEY_TO_OP[char];
    if (op != null) {
      const result = insertOp(formula, caret, op);
      setFormula(result.tokens);
      return result.caret;
    }
    if (char === "(") {
      const result = insertOperand(formula, caret, {
        key: newKey(),
        kind: "paren",
        side: "(",
      });
      setFormula(result.tokens);
      return result.caret;
    }
    if (char === ")") {
      setFormula(
        formula.toSpliced(caret, 0, {
          key: newKey(),
          kind: "paren",
          side: ")",
        }),
      );
      return caret + 1;
    }
    if (char === "|") {
      const before = formula[caret - 1];
      if (before?.kind === "term") {
        setFilterHost(before.key);
      }
      return caret;
    }
    return null;
  };

  const pickFormulaItem = (item: BarItem, caret: number): number => {
    if (item.id.startsWith("filter-term:")) {
      setFilterHost(item.id.slice("filter-term:".length));
      return caret;
    }
    if (item.id.startsWith("logic:")) {
      return handleFormulaChar(item.id.slice("logic:".length), caret) ?? caret;
    }
    const host = formula.find((token) => token.key === filterHost);
    if (host != null) {
      updateTerm(host.key, (filters) => [...filters, item.id]);
      setFilterHost(null);
      const canName = host.kind === "term" && canNameFilter(host.measureId);
      if (canName && segmentName(item.id) == null) {
        setNaming({ key: host.key, filter: item.id });
      } else {
        // Nothing takes the focus, and the bar would offer the next term.
        formulaInput.current?.blur();
      }
      return caret;
    }
    const result = insertOperand(formula, caret, {
      key: newKey(),
      kind: "term",
      measureId: item.id,
      filters: [],
    });
    setFormula(result.tokens);
    return result.caret;
  };

  const renderFormulaToken = (
    token: FormulaToken,
    {
      isSelected,
      isHost,
      selectedPart,
    }: { isSelected: boolean; isHost: boolean; selectedPart: string | null },
  ) => {
    const isError = hasProblem(token.key);

    if (token.kind === "paren") {
      return (
        <button
          className={cx(S.connector, S.connectorRemovable, {
            [S.selected]: isSelected,
            [S.error]: isError,
          })}
          aria-label="Remove"
          onClick={() => removeToken(token.key)}
        >
          <span className={S.connectorLabel}>{token.side}</span>
          <span className={S.connectorIcon}>
            <Icon name="close" size={12} />
          </span>
        </button>
      );
    }

    if (token.kind === "op") {
      if (isEditing(token.key, "op")) {
        return (
          <span className={cx(S.connector, S.connectorEditing)}>
            <InlineSuggest
              placeholder={token.op}
              getItems={(query) => search(OP_OPTIONS, query)}
              onPick={(item) => {
                replaceToken(token.key, { ...token, op: toOp(item.id) });
                finish();
              }}
              onCancel={(isEscape) => cancel(isEscape)}
              onBackspaceEmpty={() => {
                removeToken(token.key);
                finish();
              }}
            />
          </span>
        );
      }
      return (
        <button
          className={cx(S.connector, {
            [S.selected]: isSelected,
            [S.error]: isError,
          })}
          onClick={() => setEditing({ key: token.key, part: "op" })}
        >
          {token.op}
        </button>
      );
    }

    const name = measureName(token.measureId);
    const pill = (
      <span
        className={cx(S.pill, {
          [S.selected]: isSelected,
          [S.pillHost]: isHost,
          [S.error]: isError,
        })}
      >
        {isEditing(token.key, "measure") ? (
          <span className={cx(S.seg, S.segEditing)}>
            <InlineSuggest
              placeholder={name}
              getItems={searchTerms}
              onPick={(item) => {
                replaceToken(token.key, { ...token, measureId: item.id });
                finish();
              }}
              onCancel={(isEscape) => cancel(isEscape)}
              onBackspaceEmpty={() => {
                removeToken(token.key);
                finish();
              }}
            />
          </span>
        ) : pillActions === "menu" ? (
          <Menu position="bottom-start" offset={8}>
            <Menu.Target>
              <button
                className={cx(S.seg, S.segMeasure, {
                  [S.partSelected]: selectedPart === "measure",
                })}
              >
                {name}
              </button>
            </Menu.Target>
            <Menu.Dropdown>
              <Menu.Item
                leftSection={<Icon name="filter" />}
                onClick={() => startFilter(token.key)}
              >
                {`Filter ${name}`}
              </Menu.Item>
              <Menu.Item
                leftSection={<Icon name="refresh" />}
                onClick={() => setEditing({ key: token.key, part: "measure" })}
              >
                Replace
              </Menu.Item>
              <Menu.Item
                leftSection={<Icon name="close" />}
                onClick={() => removeToken(token.key)}
              >
                Remove
              </Menu.Item>
            </Menu.Dropdown>
          </Menu>
        ) : (
          <button
            className={cx(S.seg, S.segMeasure, {
              [S.partSelected]: selectedPart === "measure",
            })}
            onClick={() => setEditing({ key: token.key, part: "measure" })}
          >
            {name}
          </button>
        )}
        {token.filters.map((filter) =>
          isEditing(token.key, `filter:${filter}`) ? (
            <span key={filter} className={S.filterPart}>
              <span className={S.pipe}>|</span>
              <span className={cx(S.seg, S.segEditing)}>
                <InlineSuggest
                  placeholder={filterLabel(filter)}
                  initialQuery={filterLabel(filter)}
                  title="Filter by"
                  getItems={(query) =>
                    filtersForTerm(
                      token.measureId,
                      query,
                      token.filters.filter((f) => f !== filter),
                    )
                  }
                  onPick={(item) => {
                    updateTerm(token.key, (filters) =>
                      filters.map((f) => (f === filter ? item.id : f)),
                    );
                    finish();
                  }}
                  onCancel={(isEscape) => cancel(isEscape)}
                  onBackspaceEmpty={() => {
                    updateTerm(token.key, (filters) =>
                      filters.filter((f) => f !== filter),
                    );
                    finish();
                  }}
                />
              </span>
            </span>
          ) : (
            <span key={filter} className={S.filterPart}>
              <span className={S.pipe}>|</span>
              <Tooltip
                label={segmentFilter(filter)}
                disabled={segmentName(filter) == null}
              >
                <button
                  className={cx(S.seg, S.segFilter, {
                    [S.partSelected]: selectedPart === `filter:${filter}`,
                  })}
                  onClick={() =>
                    setEditing({ key: token.key, part: `filter:${filter}` })
                  }
                >
                  {segmentName(filter) != null && (
                    <Icon name="segment" size={12} />
                  )}
                  {filterLabel(filter)}
                </button>
              </Tooltip>
              {segmentName(filter) == null &&
                canNameFilter(token.measureId) && (
                  <NameFilter
                    filter={filterLabel(filter)}
                    defaultOpen={
                      naming?.key === token.key && naming.filter === filter
                    }
                    onClose={() => setNaming(null)}
                    onSave={(name) => {
                      const saved = onNameFilter(token.measureId, filter, name);
                      updateTerm(token.key, (filters) =>
                        filters.map((f) => (f === filter ? saved : f)),
                      );
                    }}
                  />
                )}
            </span>
          ),
        )}
        {pillActions === "inline" && !isHost && (
          <Tooltip label={`Filter ${name}`}>
            <button
              className={S.pillAction}
              aria-label={`Filter ${name}`}
              onMouseDown={(event) => event.preventDefault()}
              onClick={(event) => {
                event.stopPropagation();
                startFilter(token.key);
              }}
            >
              <Icon name="filter" size={12} />
            </button>
          </Tooltip>
        )}
        <Icon
          name="close"
          size={12}
          className={S.removeIcon}
          aria-label="Remove"
          onMouseDown={(event) => event.preventDefault()}
          onClick={(event) => {
            event.stopPropagation();
            removeToken(token.key);
          }}
        />
      </span>
    );
    if (pillActions !== "chip") {
      return pill;
    }
    return (
      <HoverCard
        position="bottom-start"
        offset={2}
        openDelay={150}
        closeDelay={100}
        disabled={isHost || editing?.key === token.key}
      >
        <HoverCard.Target>{pill}</HoverCard.Target>
        <HoverCard.Dropdown className={S.filterChipDropdown}>
          <button
            className={S.filterChip}
            onMouseDown={(event) => event.preventDefault()}
            onClick={() => startFilter(token.key)}
          >
            <Icon name="filter_plus" size={12} />
            Filter
          </button>
        </HoverCard.Dropdown>
      </HoverCard>
    );
  };

  const formulaBar = (
    <TokenBar
      tokens={formula}
      inputRef={formulaInput}
      placeholder="Type a measure or metric, like Revenue − Cost"
      hasError={formula.some((token) => hasProblem(token.key))}
      renderToken={renderFormulaToken}
      isConnector={(token) => token.kind !== "term"}
      getItems={getFormulaItems}
      onPick={pickFormulaItem}
      onKeyChar={handleFormulaChar}
      onDelete={(index) => {
        setFormula(formula.toSpliced(index, 1));
        return index;
      }}
      onOpenToken={(index) => {
        const token = formula[index];
        if (token.kind === "paren") {
          removeToken(token.key);
        } else {
          setEditing({
            key: token.key,
            part: token.kind === "term" ? "measure" : "op",
          });
        }
      }}
      getParts={(token) =>
        token.kind === "term"
          ? ["measure", ...token.filters.map((f) => `filter:${f}`)]
          : []
      }
      onOpenPart={(index, part) =>
        setEditing({ key: formula[index].key, part })
      }
      onDeletePart={(index, part) => {
        const token = formula[index];
        if (part === "measure") {
          removeToken(token.key);
          return index;
        }
        const filter = part.slice("filter:".length);
        updateTerm(token.key, (filters) => filters.filter((f) => f !== filter));
        // After the pill, so the next arrow steps back into it.
        return index + 1;
      }}
      inputHostKey={filterHost}
      title={filterHost != null ? "Filter by" : undefined}
      hostPrefix={<span className={S.pipe}>|</span>}
      onExitHost={() => setFilterHost(null)}
    />
  );

  return (
    <Stack gap="xs">
      <Box className={S.explorerBox}>{formulaBar}</Box>
      {problem && (
        <Text size="sm" c="feedback-negative">
          {problem.message}
        </Text>
      )}
    </Stack>
  );
}

/**
 * Gives a typed-out filter a name: it becomes a segment on the measure's
 * table, and the pill reads "Revenue | Large orders".
 */
function NameFilter({
  filter,
  defaultOpen,
  onClose,
  onSave,
}: {
  /** The typed-out filter, as the pill shows it. */
  filter: string;
  /** Open from the start, for a filter that was just typed. */
  defaultOpen: boolean;
  onClose: () => void;
  onSave: (name: string) => void;
}) {
  return (
    <NamePopover
      defaultOpen={defaultOpen}
      onClose={onClose}
      onSave={onSave}
      label="Name this filter"
      icon="label"
      inputIcon="segment"
      placeholder={filter}
      actionLabel="Save segment"
    />
  );
}

// Copied with it: explorer_v2 doesn't export the popup.
function NamePopover({
  defaultOpen,
  onClose,
  onSave,
  label,
  icon,
  inputIcon,
  placeholder,
  actionLabel,
}: {
  defaultOpen: boolean;
  onClose: () => void;
  onSave: (name: string) => void;
  label: string;
  icon: "label";
  inputIcon: "segment";
  placeholder: string;
  actionLabel: string;
}) {
  const [isOpen, setIsOpen] = useState(defaultOpen);
  const [name, setName] = useState("");
  const trimmed = name.trim();
  const toggle = (next: boolean) => {
    setIsOpen(next);
    if (!next) {
      onClose();
    }
  };
  const save = () => {
    if (trimmed !== "") {
      onSave(trimmed);
      toggle(false);
    }
  };
  return (
    <Popover
      opened={isOpen}
      onChange={toggle}
      position="bottom-start"
      trapFocus
    >
      <Popover.Target>
        <Tooltip label={label} disabled={isOpen}>
          <button
            className={S.pillAction}
            aria-label={label}
            aria-expanded={isOpen}
            onClick={() => toggle(!isOpen)}
          >
            <Icon name={icon} size={12} />
          </button>
        </Tooltip>
      </Popover.Target>
      <Popover.Dropdown>
        <Stack gap="sm" p="md" w="18rem">
          <TextInput
            data-autofocus
            aria-label={label}
            leftSection={<Icon name={inputIcon} c="text-brand" />}
            placeholder={placeholder}
            value={name}
            onChange={(event) => setName(event.target.value)}
            onKeyDown={(event) => {
              event.stopPropagation();
              if (event.key === "Enter") {
                save();
              }
            }}
          />
          <Group justify="flex-end">
            <Button
              variant="filled"
              size="compact-md"
              disabled={trimmed === ""}
              onClick={save}
            >
              {actionLabel}
            </Button>
          </Group>
        </Stack>
      </Popover.Dropdown>
    </Popover>
  );
}
