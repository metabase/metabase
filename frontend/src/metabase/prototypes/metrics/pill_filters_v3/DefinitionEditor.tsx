import cx from "classnames";
import { useEffect, useRef, useState } from "react";

import { ForwardRefLink } from "metabase/common/components/Link";
import {
  useIsReadOnly,
  useIsV5,
  useIsV7,
  useMeasureCreateStyle,
} from "metabase/common/metrics/definition-prototype";
import { Box, Group, Icon, Menu, Stack, Text, Tooltip } from "metabase/ui";

import S from "../explorer_v3/Explorer.module.css";
import { type BarItem, InlineSuggest, TokenBar } from "../explorer_v3/TokenBar";
import {
  bestMatch,
  promptWords,
  splitByOperators,
} from "../explorer_v3/fakeAi";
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
import { NEW_SEGMENT_PREFIX } from "../explorer_v3/segments";

import { AddFilterPopover } from "./AddFilterPopover";
import { DraftMeasure, DraftSegment } from "./V7Drafts";
import {
  DRAFT_MEASURE_ID,
  DRAFT_SEGMENT_ID,
  type InlineSegments,
} from "./inlineCreate";
import { useOpenEntity } from "./openEntity";
import { ColumnMeasureDraft } from "./popover_create/ColumnMeasurePill";
import { ExpressionPopover } from "./popover_create/ExpressionPopover";
import { MeasureFormulaBar } from "./popover_create/MeasureFormulaBar";
import {
  MeasurePopover,
  popoverStyleOf,
} from "./popover_create/MeasurePopover";
import PopoverS from "./popover_create/MeasurePopover.module.css";
import {
  COLUMN_MEASURE_PREFIX,
  type ColumnMeasure,
  functionsFor,
} from "./popover_create/columnMeasures";
import { useColumnMeasures } from "./popover_create/useColumnMeasures";

/** Picking this opens New measure; what follows is the table, then a suggested name. */
export const NEW_MEASURE_PREFIX = "new-measure:";
const NEW_MEASURE_SEP = "::";

/**
 * The measure options with a New measure action under each table, so a
 * measure can be made on the spot. Every term of a metric is a named measure.
 */
export function withNewMeasures(
  items: BarItem[],
  query: string,
  isV5 = false,
): BarItem[] {
  const matching = search(items, query);
  if (isV5) {
    const name = query.trim();
    return [
      ...matching,
      {
        id: `${NEW_MEASURE_PREFIX}${NEW_MEASURE_SEP}${name}`,
        label: name ? `New measure “${name}”` : "New measure",
        icon: "add",
        section: "Create",
        isSectionUntitled: true,
        isAction: true,
      },
    ];
  }
  const tables = [
    ...new Set(
      items.flatMap((item) =>
        item.icon === "ruler" && item.section ? [item.section] : [],
      ),
    ),
  ];
  const name = query.trim();
  const withMatches = tables.filter((table) =>
    matching.some((item) => item.section === table),
  );
  const offered = withMatches.length > 0 ? withMatches : tables;
  return offered.reduce((acc, table) => {
    const action: BarItem = {
      id: `${NEW_MEASURE_PREFIX}${table}${NEW_MEASURE_SEP}${name}`,
      label: name ? `New measure “${name}”` : "New measure",
      icon: "add",
      section: table,
      sectionIcon: "table",
      isAction: true,
    };
    const at = acc.findLastIndex((item) => item.section === table);
    return at < 0 ? [...acc, action] : acc.toSpliced(at + 1, 0, action);
  }, matching);
}

export const parseNewMeasure = (id: string) => {
  const [table, name = ""] = id
    .slice(NEW_MEASURE_PREFIX.length)
    .split(NEW_MEASURE_SEP);
  return { table, name };
};

type Editing = { key: string; part: string };

/**
 * The definition of a metric: math over measures in a keyboard-first bar,
 * each pill filtered only by segments, plus filters on the whole metric.
 */
export function DefinitionEditor({
  draft,
  onChange,
  measureItems,
  measureName,
  segmentsForTerm,
  segmentName,
  onNewSegment,
  onNewMeasure,
  extraProblem,
  autoFocus = false,
  inlineSegments,
}: {
  /** V7: New measure and New segment are drafts in the bar, no modals. */
  inlineSegments?: InlineSegments;
  /** Puts the caret in the bar on mount, with its suggestions open. */
  autoFocus?: boolean;
  draft: MetricDraft;
  onChange: (draft: MetricDraft) => void;
  measureItems: BarItem[];
  measureName: (id: string) => string;
  /** The segments a pill can use, then New segment. */
  segmentsForTerm: (
    measureId: string,
    query: string,
    exclude: string[],
  ) => BarItem[];
  segmentName: (id: string) => string;
  /** Opens the New segment flow for the pill, with a suggested name. */
  onNewSegment: (termKey: string, name: string) => void;
  /** Opens New measure on the table; `insert` puts the saved measure in the bar. */
  onNewMeasure: (
    table: string,
    name: string,
    insert: (measureId: string) => void,
  ) => void;
  extraProblem?: FormulaProblem | null;
}) {
  const { formula } = draft;
  const setFormula = (next: FormulaToken[]) =>
    onChange({ ...draft, formula: next });

  const isV5 = useIsV5();
  const isV7 = useIsV7() && inlineSegments != null;
  const openEntityInPanel = useOpenEntity();
  const openEntity = isV7 ? openEntityInPanel : null;
  const measureCreateStyle = useMeasureCreateStyle();
  const popoverStyle = popoverStyleOf(measureCreateStyle);
  /** V8: New measure and New segment open the side panel, not drafts in the bar. */
  const isDraftCreate = isV7 && measureCreateStyle !== "sidebar";
  const isSidebarCreate = isV7 && measureCreateStyle === "sidebar";
  /** Bar below: New measure is a formula, typed in a bar under this one. */
  const isFormula = isV7 && measureCreateStyle === "formula";
  /** V7 custom expression: `=` at the draft's function opens the formula bar below. */
  const isInlineExpression = isV7 && measureCreateStyle === "inline-expression";
  /** V7 custom expression 2: the same, but in a popover under the pill. */
  const isExpressionPopover =
    isV7 && measureCreateStyle === "expression-popover";
  /** V7 custom expression: the pill whose measure is a formula, on its table. */
  const [expressionDraft, setExpressionDraft] = useState<{
    key: string;
    table: string;
  } | null>(null);
  const expressionDraftKey = expressionDraft?.key;
  /** V7 custom expression 2: Back from the popover reopens the draft on this table. */
  const [resumedDraft, setResumedDraft] = useState<{
    key: string;
    table: string;
  } | null>(null);
  /** Bar below: the name the formula bar gives the measure, shown in its pill. */
  const [formulaName, setFormulaName] = useState("");
  /** What was typed before New measure, as its name; V7 itself ignores it. */
  const [draftMeasureName, setDraftMeasureName] = useState("");
  const keepDraftMeasureName = (item: BarItem) => {
    if (
      popoverStyle != null ||
      isFormula ||
      isInlineExpression ||
      isExpressionPopover
    ) {
      setDraftMeasureName(parseNewMeasure(item.id).name);
    }
  };
  const isReadOnly = useIsReadOnly();
  const formulaInput = useRef<HTMLInputElement>(null);
  const [filterHost, setFilterHost] = useState<string | null>(null);
  const [editing, setEditing] = useState<Editing | null>(null);

  useEffect(() => {
    if (autoFocus) {
      // After the page lays out, so the suggestions open under the bar.
      const frame = requestAnimationFrame(() => formulaInput.current?.focus());
      return () => cancelAnimationFrame(frame);
    }
  }, [autoFocus]);

  const problem = findProblem(formula, measureName) ?? extraProblem ?? null;
  const hasProblem = (key: string) => problem?.keys.includes(key) ?? false;

  const isEditing = (key: string, part: string) =>
    editing?.key === key && editing.part === part;

  const finish = (input = formulaInput) => {
    setEditing(null);
    input.current?.focus();
  };

  const cancel = (isEscape: boolean, input = formulaInput) =>
    isEscape ? finish(input) : setEditing(null);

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

  const removeToken = (key: string) => {
    setFormula(formula.filter((t) => t.key !== key));
  };

  const columnMeasures = useColumnMeasures({
    onCreated: (key, measureId) =>
      setFormula(
        formula.map((t) =>
          t.key === key && t.kind === "term" ? { ...t, measureId } : t,
        ),
      ),
    onFailed: removeToken,
  });

  /** Inline: the caret attaches to the pill. Panel: the pill's segments open below. */
  const startFilter = (key: string) => {
    setFilterHost(key);
    requestAnimationFrame(() => formulaInput.current?.focus());
  };

  /** A segment picked for a pill: add it, or open New segment. */
  const addSegment = (termKey: string, item: BarItem) => {
    if (isDraftCreate && item.id.startsWith(NEW_SEGMENT_PREFIX)) {
      updateTerm(termKey, (filters) => [...filters, DRAFT_SEGMENT_ID]);
      return;
    }
    if (item.id.startsWith(NEW_SEGMENT_PREFIX)) {
      onNewSegment(termKey, item.id.slice(NEW_SEGMENT_PREFIX.length));
      return;
    }
    updateTerm(termKey, (filters) => [...filters, item.id]);
  };

  const getFormulaItems = (query: string, caret: number): BarItem[] => {
    const host = formula.find((token) => token.key === filterHost);
    if (host?.kind === "term") {
      return segmentsForTerm(host.measureId, query, host.filters);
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
        isSymbol: true,
      }),
    );
    const measures = withNewMeasures(measureItems, query, isV5);
    const matchingLogic = search(logic, query);
    // Panel placement: segments are picked in the row under the bar.
    if (isV5) {
      // New measure sits below Logic, right above Ask AI.
      const isNew = (item: BarItem) => item.id.startsWith(NEW_MEASURE_PREFIX);
      return [
        ...measures.filter((item) => !isNew(item)),
        ...matchingLogic,
        ...measures.filter(isNew),
      ];
    }
    return [...measures, ...matchingLogic];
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
        startFilter(before.key);
      }
      return caret;
    }
    return null;
  };

  const pickFormulaItem = (item: BarItem, caret: number): number => {
    if (item.id.startsWith("filter-term:")) {
      startFilter(item.id.slice("filter-term:".length));
      return caret;
    }
    if (item.id.startsWith("logic:")) {
      return handleFormulaChar(item.id.slice("logic:".length), caret) ?? caret;
    }
    const host = formula.find((token) => token.key === filterHost);
    if (host != null) {
      addSegment(host.key, item);
      setFilterHost(null);
      return caret;
    }
    if (isDraftCreate && item.id.startsWith(NEW_MEASURE_PREFIX)) {
      keepDraftMeasureName(item);
      const result = insertOperand(formula, caret, {
        key: newKey(),
        kind: "term",
        measureId: DRAFT_MEASURE_ID,
        filters: [],
      });
      setFormula(result.tokens);
      return result.caret;
    }
    if (item.id.startsWith(NEW_MEASURE_PREFIX)) {
      const { table, name } = parseNewMeasure(item.id);
      onNewMeasure(table, name, (measureId) =>
        setFormula(
          insertOperand(formula, caret, {
            key: newKey(),
            kind: "term",
            measureId,
            filters: [],
          }).tokens,
        ),
      );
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

  /**
   * Prototype: fake AI. Each part between operator words, like "Revenue
   * minus Cost", becomes the measure that matches it best, with a matching
   * segment if there is one.
   */
  const askAi = (prompt: string, caret: number): number => {
    const { parts, ops } = splitByOperators(prompt);
    const measures = measureItems.filter((item) => !item.isAction);
    let result = { tokens: formula, caret };
    parts.forEach((part, index) => {
      const words = promptWords(part);
      const measure =
        bestMatch(measures, words) ?? (index === 0 ? measures[0] : undefined);
      if (measure == null) {
        return;
      }
      const segment = bestMatch(
        segmentsForTerm(measure.id, "", []).filter(
          (item) => !item.id.startsWith(NEW_SEGMENT_PREFIX),
        ),
        words.filter((word) => !matchesWord(measure, word)),
      );
      if (index > 0 && result.caret > caret) {
        result = insertOp(result.tokens, result.caret, ops[index - 1]);
      }
      result = insertOperand(result.tokens, result.caret, {
        key: newKey(),
        kind: "term",
        measureId: measure.id,
        filters: segment ? [segment.id] : [],
      });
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
            [S.connectorOcean]: isSidebarCreate,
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
            [S.connectorOcean]: isSidebarCreate,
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
    const pendingColumn = columnMeasures.pending[token.key];
    if (token.measureId === DRAFT_MEASURE_ID && pendingColumn) {
      return <ColumnMeasureDraft spec={pendingColumn} />;
    }
    if (
      token.measureId === DRAFT_MEASURE_ID &&
      isExpressionPopover &&
      expressionDraft != null &&
      token.key === expressionDraftKey
    ) {
      return (
        <ExpressionPopover
          table={expressionDraft.table}
          onBack={() => {
            setResumedDraft(expressionDraft);
            setExpressionDraft(null);
          }}
          onCancel={(isEscape) => {
            removeToken(token.key);
            setExpressionDraft(null);
            cancel(isEscape);
          }}
        />
      );
    }
    const isFormulaPill =
      isFormula || (isInlineExpression && token.key === expressionDraftKey);
    if (token.measureId === DRAFT_MEASURE_ID && isFormulaPill) {
      return (
        <span className={cx(S.pill, PopoverS.ghost)}>
          {formulaName || draftMeasureName || "New measure"}
        </span>
      );
    }
    if (token.measureId === DRAFT_MEASURE_ID && popoverStyle != null) {
      return (
        <MeasurePopover
          style={popoverStyle}
          initialName={draftMeasureName}
          onCreated={(measureId) => {
            replaceToken(token.key, { ...token, measureId });
            finish();
          }}
          onCancel={(isEscape) => {
            removeToken(token.key);
            cancel(isEscape);
          }}
        />
      );
    }
    if (token.measureId === DRAFT_MEASURE_ID) {
      return (
        <span
          className={cx(S.pill, S.draftPill, {
            [S.megaPill]: measureCreateStyle === "pill-expression",
          })}
        >
          <DraftMeasure
            initialTable={
              resumedDraft?.key === token.key ? resumedDraft.table : undefined
            }
            onCreated={(measureId) => {
              replaceToken(token.key, { ...token, measureId });
              finish();
            }}
            isPillExpression={measureCreateStyle === "pill-expression"}
            onExpression={
              isInlineExpression || isExpressionPopover
                ? (table) => {
                    setFormulaName("");
                    setExpressionDraft({ key: token.key, table });
                  }
                : undefined
            }
            onCancel={(isEscape) => {
              removeToken(token.key);
              cancel(isEscape);
            }}
          />
        </span>
      );
    }
    // Bar below: a measure made from a column here switches its function.
    const fromColumn = columnMeasures.created[token.measureId];
    // V7 and later: a measure or metric opens in the page's side panel.
    const isMeasure = token.measureId.startsWith("measure:");
    const canOpen =
      openEntity != null &&
      (isMeasure || token.measureId.startsWith("metric:"));
    return (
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
              getItems={(query) => withNewMeasures(measureItems, query, isV5)}
              onPick={(item) => {
                if (isDraftCreate && item.id.startsWith(NEW_MEASURE_PREFIX)) {
                  keepDraftMeasureName(item);
                  replaceToken(token.key, {
                    ...token,
                    measureId: DRAFT_MEASURE_ID,
                  });
                  setEditing(null);
                  return;
                }
                if (item.id.startsWith(NEW_MEASURE_PREFIX)) {
                  const { table, name: suggested } = parseNewMeasure(item.id);
                  onNewMeasure(table, suggested, (measureId) =>
                    replaceToken(token.key, { ...token, measureId }),
                  );
                  setEditing(null);
                  return;
                }
                replaceToken(token.key, { ...token, measureId: item.id });
                finish();
              }}
              onCancel={(isEscape) => cancel(isEscape)}
            />
          </span>
        ) : (
          <Menu position="bottom-start" offset={8}>
            <Menu.Target>
              <button
                className={cx(S.seg, S.segMeasure, {
                  [S.partSelected]: selectedPart === "measure",
                })}
              >
                {name}
                {fromColumn && <Icon name="chevrondown" size={10} />}
              </button>
            </Menu.Target>
            <Menu.Dropdown p="xs">
              {fromColumn && (
                <ColumnMeasureMenuItems
                  measure={fromColumn}
                  onFunction={(fn) =>
                    columnMeasures.changeFunction(token.measureId, fn, name)
                  }
                />
              )}
              <Menu.Item
                leftSection={<Icon name="filter" />}
                onClick={() => startFilter(token.key)}
              >
                Filter {name}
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
              {canOpen && (
                <>
                  <Menu.Divider mx={0} />
                  <Menu.Item
                    leftSection={<Icon name={isMeasure ? "ruler" : "metric"} />}
                    onClick={() => openEntity(token.measureId)}
                  >
                    View details
                  </Menu.Item>
                </>
              )}
            </Menu.Dropdown>
          </Menu>
        )}
        {token.filters.map((id) =>
          id === DRAFT_SEGMENT_ID && inlineSegments ? (
            <DraftSegment
              key={id}
              measureId={token.measureId}
              inline={inlineSegments}
              onCreated={(segmentId) => {
                updateTerm(token.key, (filters) =>
                  filters.map((f) => (f === id ? segmentId : f)),
                );
                finish();
              }}
              onCancel={(isEscape) => {
                updateTerm(token.key, (filters) =>
                  filters.filter((f) => f !== id),
                );
                cancel(isEscape);
              }}
            />
          ) : isEditing(token.key, `filter:${id}`) ? (
            <span key={id} className={cx(S.seg, S.segEditing)}>
              <span className={S.pipe}>·</span>
              <InlineSuggest
                placeholder={segmentName(id)}
                title="Filter by segment"
                getItems={(query) =>
                  segmentsForTerm(
                    token.measureId,
                    query,
                    token.filters.filter((f) => f !== id),
                  )
                }
                onPick={(item) => {
                  if (isDraftCreate && item.id.startsWith(NEW_SEGMENT_PREFIX)) {
                    updateTerm(token.key, (filters) =>
                      filters.map((f) => (f === id ? DRAFT_SEGMENT_ID : f)),
                    );
                    setEditing(null);
                    return;
                  }
                  if (item.id.startsWith(NEW_SEGMENT_PREFIX)) {
                    updateTerm(token.key, (filters) =>
                      filters.filter((f) => f !== id),
                    );
                    onNewSegment(
                      token.key,
                      item.id.slice(NEW_SEGMENT_PREFIX.length),
                    );
                    setEditing(null);
                    return;
                  }
                  updateTerm(token.key, (filters) =>
                    filters.map((f) => (f === id ? item.id : f)),
                  );
                  finish();
                }}
                onCancel={(isEscape) => cancel(isEscape)}
                onBackspaceEmpty={() => {
                  updateTerm(token.key, (filters) =>
                    filters.filter((f) => f !== id),
                  );
                  finish();
                }}
              />
            </span>
          ) : (
            <button
              key={id}
              className={cx(S.seg, S.segFilter, {
                [S.partSelected]: selectedPart === `filter:${id}`,
              })}
              onClick={() =>
                setEditing({ key: token.key, part: `filter:${id}` })
              }
            >
              <span className={S.pipe}>·</span>
              {segmentName(id)}
            </button>
          ),
        )}
        {!isSidebarCreate ? (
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
        ) : null}
      </span>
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
      ai={
        isV5
          ? {
              placeholder: "Describe the metric",
              loadingText: "Creating the definition with AI…",
              onAsk: askAi,
            }
          : undefined
      }
      onKeyChar={handleFormulaChar}
      onDelete={(index) => {
        removeToken(formula[index].key);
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
        return index + 1;
      }}
      inputHostKey={filterHost}
      title={filterHost != null ? "Filter by segment" : undefined}
      hostPrefix={<span className={S.pipe}>·</span>}
      onExitHost={() => setFilterHost(null)}
    />
  );

  const problemText = problem && (
    <Text size="sm" c="feedback-negative">
      {problem.message}
    </Text>
  );

  if (isReadOnly) {
    return (
      <ReadOnlyFormula
        formula={formula}
        measureName={measureName}
        segmentName={segmentName}
      />
    );
  }

  const formulaDraft = formula.find(
    (token): token is Extract<FormulaToken, { kind: "term" }> =>
      isDraftMeasure(token) &&
      (isFormula || (isInlineExpression && token.key === expressionDraftKey)),
  );

  return (
    <Stack gap="xs">
      <Box className={S.explorerBox}>
        <Group gap={0} wrap="nowrap" align="flex-start">
          <Box flex={1} miw={0}>
            {formulaBar}
          </Box>
          <AddFilterPopover
            formula={formula}
            measureName={measureName}
            segmentsForTerm={segmentsForTerm}
            onPick={addSegment}
          />
        </Group>
        {formulaDraft && !columnMeasures.pending[formulaDraft.key] && (
          <MeasureFormulaBar
            key={formulaDraft.key}
            initialName={draftMeasureName}
            initialTable={isFormula ? undefined : expressionDraft?.table}
            onNameChange={setFormulaName}
            onPick={(itemId) => {
              if (itemId.startsWith(COLUMN_MEASURE_PREFIX)) {
                columnMeasures.start(formulaDraft.key, itemId);
              } else {
                replaceToken(formulaDraft.key, {
                  ...formulaDraft,
                  measureId: itemId,
                });
              }
              finish();
            }}
            onCreated={(measureId) => {
              replaceToken(formulaDraft.key, { ...formulaDraft, measureId });
              setExpressionDraft(null);
              finish();
            }}
            onCancel={() => {
              removeToken(formulaDraft.key);
              setExpressionDraft(null);
              finish();
            }}
          />
        )}
      </Box>
      {problemText}
    </Stack>
  );
}

/** Bar below: the functions a column measure can switch to. */
function ColumnMeasureMenuItems({
  measure,
  onFunction,
}: {
  measure: ColumnMeasure;
  onFunction: (fn: string) => void;
}) {
  const functions = functionsFor(measure);
  return (
    <>
      {functions.length > 0 && <Menu.Label>Function</Menu.Label>}
      {functions.map((fn) => (
        <Menu.Item
          key={fn.short}
          rightSection={
            fn.short === measure.fn ? <Icon name="check" aria-hidden /> : null
          }
          onClick={() => onFunction(fn.short)}
        >
          {fn.label}
        </Menu.Item>
      ))}
      {functions.length > 0 && <Menu.Divider />}
    </>
  );
}

const isDraftMeasure = (token: FormulaToken) =>
  token.kind === "term" && token.measureId === DRAFT_MEASURE_ID;

const matchesWord = (item: BarItem, word: string) =>
  item.label.toLowerCase().includes(word);

/**
 * The expression bar's pills, as they look, with nothing to remove. With
 * `hrefOf`, a pill is a link to its measure or metric.
 */
export function ReadOnlyFormula({
  formula,
  measureName,
  segmentName,
  hrefOf,
  isBare = false,
}: {
  formula: FormulaToken[];
  measureName: (id: string) => string;
  segmentName: (id: string) => string;
  hrefOf?: (id: string) => string | undefined;
  /** No background or padding of its own, for inside a card. */
  isBare?: boolean;
}) {
  return (
    // Bare: no explorer box, whose background doubles the card's and whose
    // overflow crops the pills' hover ring.
    <Box className={cx({ [S.explorerBox]: !isBare })}>
      <Box className={cx(S.bar, S.readOnly, { [S.readOnlyBare]: isBare })}>
        {formula.map((token) => {
          if (token.kind !== "term") {
            return (
              <span key={token.key} className={S.connector}>
                {token.kind === "op" ? token.op : token.side}
              </span>
            );
          }
          const href = hrefOf?.(token.measureId);
          const parts = (
            <>
              <span className={cx(S.seg, S.segMeasure)}>
                {measureName(token.measureId)}
              </span>
              {token.filters.map((id) => (
                <span key={id} className={cx(S.seg, S.segFilter)}>
                  <span className={S.pipe}>·</span>
                  {segmentName(id)}
                </span>
              ))}
            </>
          );
          return href ? (
            <Tooltip key={token.key} label="Click to open">
              <ForwardRefLink to={href} className={cx(S.pill, S.pillLink)}>
                {parts}
              </ForwardRefLink>
            </Tooltip>
          ) : (
            <span key={token.key} className={S.pill}>
              {parts}
            </span>
          );
        })}
      </Box>
    </Box>
  );
}
