import cx from "classnames";
import {
  Fragment,
  type KeyboardEvent,
  type ReactNode,
  type RefObject,
  useEffect,
  useLayoutEffect,
  useRef,
  useState,
} from "react";
import { useLatest } from "react-use";

import { Icon, Loader, Popover, Tooltip } from "metabase/ui";
import type { IconName } from "metabase-types/api";

import S from "./Explorer.module.css";
import { AI_PREFIX, ASK_AI_ID, FAKE_AI_DELAY_MS } from "./fakeAi";

export const DROPDOWN_WIDTH = 360;

/**
 * How far right of the popover's target its anchor starts, so the popover
 * lines up with the pill it's about instead of the bar or the input.
 */
function useAnchorShift(
  targetRef: RefObject<HTMLElement | null>,
  getAnchor: () => HTMLElement | null | undefined,
) {
  const [shift, setShift] = useState(0);
  // Measured after every render; it only sets state when the shift changed.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  useLayoutEffect(() => {
    const target = targetRef.current;
    const anchor = getAnchor();
    const next =
      target && anchor
        ? Math.round(
            anchor.getBoundingClientRect().left -
              target.getBoundingClientRect().left,
          )
        : 0;
    if (next !== shift) {
      setShift(next);
    }
  });
  return shift;
}

/** An option in a dropdown, shaped like the filter bar's suggestions. */
export type BarItem = {
  id: string;
  label: string;
  icon?: IconName;
  /** Grey text after the label. */
  description?: string;
  /** Monospace text at the right end, like the key that types an operator. */
  hint?: string;
  /** Other texts that find this option, like "-" for Subtract. */
  aliases?: string[];
  /** A bold header above this option and the next ones in the same section. */
  section?: string;
  sectionIcon?: IconName;
  /** The section is set apart by its divider only, with no heading. */
  isSectionUntitled?: boolean;
  /** Shown but not pickable here, like `)` with no open group. */
  disabled?: boolean;
  /** Behind an info icon that shows on hover, like how a measure is calculated. */
  info?: string;
  /** Shown like a button, in bold brand colour, like New segment. */
  isAction?: boolean;
  /** Grey, like Back. */
  isMuted?: boolean;
  /** The label is a symbol, like `(`: coloured like the other options' icons. */
  isSymbol?: boolean;
};

/** An option whose id starts with this fills the input instead of picking, like a filter's column. */
export const DRAFT_PREFIX = "draft:";

export type TokenState = {
  index: number;
  isSelected: boolean;
  /** The caret input is attached to this token's right edge. */
  isHost: boolean;
  /** The part of this token the arrow keys landed on, e.g. one of its filters. */
  selectedPart: string | null;
};

export const matchesItem = (item: BarItem, query: string) => {
  const text = query.trim().toLowerCase();
  return [item.label, item.description, item.section, ...(item.aliases ?? [])]
    .filter((value) => value != null)
    .some((value) => value.toLowerCase().includes(text));
};

type TokenBarProps<T extends { key: string }> = {
  tokens: T[];
  inputRef: RefObject<HTMLInputElement | null>;
  placeholder: string;
  /** A red outline, for a definition that doesn't add up. */
  hasError?: boolean;
  renderToken: (token: T, state: TokenState) => ReactNode;
  isConnector?: (token: T) => boolean;
  /** What the dropdown offers for the typed text at the caret. */
  getItems: (query: string, caret: number) => BarItem[];
  /** Applies a picked item; returns the caret afterwards. */
  onPick: (item: BarItem, caret: number) => number;
  /** A key typed with an empty input, e.g. `+`; returns the new caret if handled. */
  onKeyChar?: (char: string, caret: number) => number | null;
  /** Removes a token; returns the caret afterwards. */
  onDelete: (index: number) => number;
  /** Enter on a selected token starts to edit it. */
  onOpenToken: (index: number) => void;
  /** A token whose right edge holds the input instead of the caret (filter drafts). */
  inputHostKey?: string | null;
  hostPrefix?: ReactNode;
  onExitHost?: () => void;
  /** The caret input lost focus. */
  onBlur?: () => void;
  /** The parts the arrow keys step through inside a token; fewer than two: none. */
  getParts?: (token: T) => string[];
  /** Enter on a selected part starts to edit it. */
  onOpenPart?: (index: number, part: string) => void;
  /** Backspace or Delete on a selected part removes it; returns the caret afterwards. */
  onDeletePart?: (index: number, part: string) => number;
  /** A heading at the top of the dropdown, like "Filter by". */
  title?: string;
  /**
   * Prototype: requests to a fake AI, after a hidden "?" or from Ask AI.
   * `onAsk` applies the answer; returns the caret afterwards.
   */
  ai?: {
    placeholder: string;
    loadingText: string;
    onAsk: (prompt: string, caret: number) => number;
  };
};

/**
 * Prototype: a flat row of tokens with one caret, after the filter expression
 * bar. Type to get suggestions, Enter or Tab picks, arrows move the caret,
 * Backspace selects the token before the caret and a second Backspace deletes
 * it, Enter on a selected token edits it. Everything is also clickable.
 */
export function TokenBar<T extends { key: string }>({
  tokens,
  inputRef,
  placeholder,
  hasError = false,
  renderToken,
  isConnector,
  getItems,
  onPick,
  onKeyChar,
  onDelete,
  onOpenToken,
  inputHostKey,
  hostPrefix,
  onExitHost,
  onBlur,
  getParts,
  onOpenPart,
  onDeletePart,
  title,
  ai,
}: TokenBarProps<T>) {
  const [caret, setCaret] = useState(tokens.length);
  const [query, setQuery] = useState("");
  const [isAsking, setIsAsking] = useState(false);
  const latestAi = useLatest(ai);
  const isAiMode =
    ai != null &&
    inputHostKey == null &&
    query.trimStart().startsWith(AI_PREFIX);
  const inputText = isAiMode
    ? query.trimStart().slice(AI_PREFIX.length)
    : query;
  const [selected, setSelected] = useState<number | null>(null);
  const [isFocused, setIsFocused] = useState(false);
  const [partSel, setPartSel] = useState<{
    index: number;
    part: string;
  } | null>(null);
  const partsOf = (index: number) => {
    const token = tokens[index];
    const parts = token && getParts ? getParts(token) : [];
    return parts.length > 1 ? parts : [];
  };

  const clampedCaret = Math.min(caret, tokens.length);
  const barRef = useRef<HTMLDivElement>(null);
  const draftRef = useRef<HTMLSpanElement>(null);
  const hostSlotRef = useRef<HTMLSpanElement>(null);
  // A filter on a pill opens under that pill; anything else, under the caret.
  const shift = useAnchorShift(barRef, () =>
    inputHostKey != null ? hostSlotRef.current : draftRef.current,
  );
  const items =
    isAiMode || isAsking ? [] : withAskAi(getItems(query, clampedCaret));
  const list = useSuggestionList(items, query);
  const hasSelection = selected != null || partSel != null;
  const isDropdownOpen = isFocused && !hasSelection && items.length > 0;

  const moveCaret = (next: number) => {
    setCaret(Math.max(0, Math.min(tokens.length, next)));
    setSelected(null);
    setPartSel(null);
  };

  // After an insert, `tokens` is still the pre-insert list, so don't clamp to
  // its length here; rendering clamps via `clampedCaret`.
  const placeCaretAfterInsert = (next: number) => {
    setCaret(Math.max(0, next));
    setSelected(null);
    setPartSel(null);
  };

  const focusAt = (next: number) => {
    moveCaret(next);
    inputRef.current?.focus();
  };

  const ask = (prompt: string) => {
    if (prompt.trim() === "") {
      return;
    }
    setIsAsking(true);
    setTimeout(() => {
      const next = latestAi.current?.onAsk(prompt.trim(), clampedCaret);
      setIsAsking(false);
      setQuery("");
      placeCaretAfterInsert(next ?? clampedCaret);
      requestAnimationFrame(() => inputRef.current?.focus());
    }, FAKE_AI_DELAY_MS);
  };

  function withAskAi(options: BarItem[]) {
    const text = query.trim();
    if (ai == null || inputHostKey != null) {
      return options;
    }
    const askItem: BarItem = {
      id: ASK_AI_ID,
      label: text ? `Ask AI “${text}”` : "Ask AI",
      icon: "sparkles",
      section: "AI",
      isSectionUntitled: true,
      isAction: true,
    };
    // A sentence is likely a request, so the AI comes first.
    return text.includes(" ") ? [askItem, ...options] : [...options, askItem];
  }

  const pick = (item: BarItem) => {
    if (item.id === ASK_AI_ID) {
      // With nothing typed, it opens an empty request to describe.
      if (query.trim() === "") {
        setQuery(AI_PREFIX);
      } else {
        ask(query);
      }
      return;
    }
    if (item.id.startsWith(DRAFT_PREFIX)) {
      setQuery(item.id.slice(DRAFT_PREFIX.length));
      return;
    }
    const next = onPick(item, clampedCaret);
    setQuery("");
    placeCaretAfterInsert(next);
  };

  const handleAiKeyDown = (event: KeyboardEvent<HTMLInputElement>) => {
    if (event.key === "Enter") {
      event.preventDefault();
      ask(inputText);
    } else if (
      event.key === "Escape" ||
      (event.key === "Backspace" && inputText.length === 0)
    ) {
      event.preventDefault();
      setQuery("");
    }
  };

  const handleKeyDown = (event: KeyboardEvent<HTMLInputElement>) => {
    const isEmpty = query.length === 0;

    if (isAiMode) {
      handleAiKeyDown(event);
      return;
    }

    if (partSel != null && isEmpty) {
      const parts = partsOf(partSel.index);
      const at = parts.indexOf(partSel.part);
      if (event.key === "ArrowLeft") {
        event.preventDefault();
        if (at > 0) {
          setPartSel({ index: partSel.index, part: parts[at - 1] });
        } else {
          moveCaret(partSel.index);
        }
        return;
      }
      if (event.key === "ArrowRight") {
        event.preventDefault();
        if (at >= 0 && at < parts.length - 1) {
          setPartSel({ index: partSel.index, part: parts[at + 1] });
        } else {
          moveCaret(partSel.index + 1);
        }
        return;
      }
      if (event.key === "Enter" || event.key === "ArrowDown") {
        event.preventDefault();
        onOpenPart?.(partSel.index, partSel.part);
        setPartSel(null);
        return;
      }
      if (event.key === "Backspace" || event.key === "Delete") {
        event.preventDefault();
        moveCaret(
          onDeletePart?.(partSel.index, partSel.part) ?? partSel.index + 1,
        );
        return;
      }
      if (event.key === "Escape") {
        moveCaret(partSel.index + 1);
        return;
      }
    }

    // A pill the arrows landed on, as in the filter bar: arrows leave it,
    // Enter or ArrowDown edit it.
    if (selected != null && isEmpty) {
      if (event.key === "ArrowLeft" || event.key === "ArrowRight") {
        event.preventDefault();
        moveCaret(selected + (event.key === "ArrowLeft" ? 0 : 1));
        return;
      }
      if (event.key === "ArrowDown") {
        event.preventDefault();
        onOpenToken(selected);
        return;
      }
    }

    if (selected != null && event.key === "Enter") {
      event.preventDefault();
      onOpenToken(selected);
      return;
    }
    if (isDropdownOpen && list.handleKeyDown(event, pick)) {
      return;
    }

    if (event.key === "Escape") {
      if (inputHostKey != null) {
        onExitHost?.();
        setQuery("");
      } else if (selected != null) {
        setSelected(null);
      } else {
        inputRef.current?.blur();
      }
      return;
    }

    if (!isEmpty) {
      return;
    }

    if (event.key === "Backspace" || event.key === "Delete") {
      event.preventDefault();
      if (inputHostKey != null) {
        onExitHost?.();
        return;
      }
      if (selected != null) {
        moveCaret(onDelete(selected));
        return;
      }
      if (event.key === "Backspace" && clampedCaret > 0) {
        setSelected(clampedCaret - 1);
      } else if (event.key === "Delete" && clampedCaret < tokens.length) {
        setSelected(clampedCaret);
      }
      return;
    }

    if (event.key === "ArrowLeft" || event.key === "ArrowRight") {
      if (inputHostKey != null) {
        return;
      }
      event.preventDefault();
      const isLeft = event.key === "ArrowLeft";
      const target = isLeft ? clampedCaret - 1 : clampedCaret;
      const parts = partsOf(target);
      if (parts.length > 0) {
        // A pill with filters: step into it, part by part.
        setSelected(null);
        setPartSel({
          index: target,
          part: isLeft ? parts[parts.length - 1] : parts[0],
        });
        return;
      }
      if (target >= 0 && target < tokens.length) {
        // Land on the pill itself, so Enter can edit it.
        setPartSel(null);
        setSelected(target);
      }
      return;
    }

    if (event.key.length === 1 && onKeyChar) {
      const next = onKeyChar(event.key, clampedCaret);
      if (next != null) {
        event.preventDefault();
        placeCaretAfterInsert(next);
      }
    }
  };

  const showPlaceholder = tokens.length === 0 && inputHostKey == null;
  const hostIndex = tokens.findIndex((token) => token.key === inputHostKey);
  const isHosted = hostIndex !== -1;
  const isEmptyCaret = !query && !showPlaceholder && !isHosted;
  const isStandaloneDraft = !isHosted && query !== "";
  const previousToken = tokens[clampedCaret - 1];
  const nextToken = tokens[clampedCaret];

  // One input node for the whole bar, placed with `order`, so moving the
  // caret never remounts it and never drops focus. Slots: 3i is the gap
  // before token i, 3i + 1 the token, 3i + 2 a draft attached to it.
  return (
    <Popover
      opened={isDropdownOpen}
      position="bottom-start"
      shadow="md"
      trapFocus={false}
      returnFocus={false}
      offset={{ mainAxis: 4, crossAxis: shift }}
    >
      <Popover.Target>
        <div
          ref={barRef}
          className={cx(S.bar, {
            [S.barFocused]: isFocused,
            [S.barError]: hasError,
          })}
          onMouseDown={(event) => {
            if (event.target === event.currentTarget) {
              event.preventDefault();
              focusAt(tokens.length);
            }
          }}
        >
          {tokens.map((token, index) => (
            <Fragment key={token.key}>
              {(index !== clampedCaret || isHosted) && (
                <Gap order={3 * index} onClick={() => focusAt(index)} />
              )}
              <span
                className={S.slot}
                style={{ order: 3 * index + 1 }}
                ref={token.key === inputHostKey ? hostSlotRef : undefined}
              >
                {renderToken(token, {
                  index,
                  isSelected: selected === index,
                  isHost: index === hostIndex,
                  selectedPart:
                    isFocused && partSel?.index === index ? partSel.part : null,
                })}
              </span>
            </Fragment>
          ))}
          {(clampedCaret !== tokens.length || isHosted) && (
            <Gap
              order={3 * tokens.length}
              onClick={() => focusAt(tokens.length)}
            />
          )}
          <span
            ref={draftRef}
            className={cx(S.slot, {
              [S.aiDraft]: isAiMode || isAsking,
              [S.aiDraftLoading]: isAsking,
              [S.draftSeg]: isHosted,
              [S.draftAfterToken]: isStandaloneDraft && previousToken,
              [S.draftBeforeToken]: isStandaloneDraft && nextToken,
              [S.gap]: isEmptyCaret,
              [S.caretSlot]: isEmptyCaret,
              [S.caretAfterConnector]:
                isEmptyCaret && previousToken && isConnector?.(previousToken),
              [S.caretBeforeConnector]:
                isEmptyCaret && nextToken && isConnector?.(nextToken),
            })}
            style={{
              order: isHosted ? 3 * hostIndex + 2 : 3 * clampedCaret,
            }}
          >
            {isHosted && hostPrefix}
            {isAsking ? (
              <Loader size={12} className={S.aiIcon} />
            ) : (
              isAiMode && (
                <Icon name="sparkles" size={14} className={S.aiIcon} />
              )
            )}
            <Tooltip
              label={
                isAsking ? ai?.loadingText : "Describe it, then press Enter"
              }
              opened={isAsking || (isFocused && isAiMode)}
              position="top-start"
            >
              <span className={S.aiTooltipTarget} />
            </Tooltip>
            <input
              ref={inputRef}
              className={cx(S.input, { [S.inputCaretHidden]: hasSelection })}
              value={inputText}
              disabled={isAsking}
              placeholder={
                isAiMode ? ai?.placeholder : showPlaceholder ? placeholder : ""
              }
              size={getInputSize(
                isAiMode ? (ai?.placeholder ?? "") : placeholder,
                showPlaceholder || isAiMode,
                inputText,
              )}
              style={{
                width: inputText ? `${inputText.length + 1}ch` : undefined,
              }}
              onChange={(event) => {
                setQuery(
                  isAiMode
                    ? AI_PREFIX + event.target.value
                    : event.target.value,
                );
                setSelected(null);
                setPartSel(null);
              }}
              onKeyDown={handleKeyDown}
              onFocus={() => setIsFocused(true)}
              onBlur={() => {
                setIsFocused(false);
                setSelected(null);
                setPartSel(null);
                // Left a pill's filter draft without picking: drop the draft.
                if (inputHostKey != null) {
                  setQuery("");
                  onExitHost?.();
                }
                onBlur?.();
              }}
            />
          </span>
        </div>
      </Popover.Target>
      <Popover.Dropdown p={0} w={DROPDOWN_WIDTH} className={S.dropdown}>
        <SuggestionList
          items={items}
          highlight={list.highlight}
          isSearching={query.trim() !== ""}
          onHover={list.setHighlight}
          onPick={pick}
          title={title}
        />
      </Popover.Dropdown>
    </Popover>
  );
}

function getInputSize(
  placeholder: string,
  hasPlaceholder: boolean,
  text: string,
) {
  return hasPlaceholder && !text ? placeholder.length : 1;
}

function Gap({ order, onClick }: { order: number; onClick: () => void }) {
  return (
    <span
      className={S.gap}
      style={{ order }}
      onMouseDown={(event) => {
        event.preventDefault();
        onClick();
      }}
    />
  );
}

/**
 * The highlighted option: the first one while the user types, none before,
 * so Enter and Tab pick what was typed and arrows pick from the full list.
 */
export function useSuggestionList(items: BarItem[], query: string) {
  const isSearching = query.trim() !== "";
  // Typing picks the first match, not a Back above the matches.
  const firstEnabled = items.findIndex(
    (item) => !item.disabled && !item.isMuted,
  );
  const [state, setState] = useState({ query, highlight: -1 });
  const highlight =
    state.query === query ? state.highlight : isSearching ? firstEnabled : -1;
  const setHighlight = (next: number) => setState({ query, highlight: next });
  const target = items[highlight]?.disabled ? undefined : items[highlight];

  const step = (direction: 1 | -1) => {
    let next = highlight + direction;
    while (items[next]?.disabled) {
      next += direction;
    }
    return next >= items.length ? highlight : Math.max(-1, next);
  };

  const handleKeyDown = (
    event: KeyboardEvent<HTMLInputElement>,
    onPick: (item: BarItem) => void,
  ) => {
    if (event.key === "ArrowDown" || event.key === "ArrowUp") {
      event.preventDefault();
      setHighlight(step(event.key === "ArrowDown" ? 1 : -1));
      return true;
    }
    if ((event.key === "Enter" || event.key === "Tab") && target) {
      event.preventDefault();
      onPick(target);
      return true;
    }
    return false;
  };

  return { highlight, setHighlight, handleKeyDown };
}

export function SuggestionList({
  items,
  highlight,
  isSearching,
  onHover,
  onPick,
  title,
}: {
  /** A heading above the options, like "Filter by". */
  title?: string;
  items: BarItem[];
  highlight: number;
  isSearching: boolean;
  onHover: (index: number) => void;
  onPick: (item: BarItem) => void;
}) {
  const listRef = useRef<HTMLDivElement>(null);
  // Keyboard moves keep the highlighted option in view.
  useEffect(() => {
    listRef.current
      ?.querySelector(`[data-option-index="${highlight}"]`)
      ?.scrollIntoView({ block: "nearest" });
  }, [highlight]);

  const heading = title && <div className={S.title}>{title}</div>;
  if (items.length === 0) {
    return (
      <>
        {heading}
        <div className={S.empty}>No results</div>
      </>
    );
  }
  return (
    <div className={S.options} ref={listRef}>
      {heading}
      {items.map((item, index) => (
        <Fragment key={item.id}>
          {item.section &&
            item.section !== items[index - 1]?.section &&
            item.isSectionUntitled &&
            index > 0 && (
              <div className={cx(S.sectionDivider, S.untitledDivider)} />
            )}
          {item.section &&
            item.section !== items[index - 1]?.section &&
            !item.isSectionUntitled && (
              <div
                className={cx(S.sectionHeader, {
                  [S.sectionDivider]: index > 0,
                })}
              >
                {item.sectionIcon && (
                  <Icon className={S.sectionIcon} name={item.sectionIcon} />
                )}
                <span>{item.section}</span>
              </div>
            )}
          <button
            className={cx(S.option, {
              [S.optionActive]: index === highlight,
              [S.optionAction]: item.isAction,
              [S.optionMuted]: item.isMuted,
            })}
            data-option-index={index}
            disabled={item.disabled}
            // Keep focus in the input while clicking an option.
            onMouseDown={(event) => event.preventDefault()}
            onMouseMove={() =>
              index !== highlight && !item.disabled && onHover(index)
            }
            onClick={() => onPick(item)}
          >
            {item.icon && <Icon name={item.icon} className={S.optionIcon} />}
            <span
              className={cx(S.optionLabel, {
                [S.optionSymbol]: item.isSymbol,
              })}
            >
              {item.label}
            </span>
            {item.description && (
              <span className={S.optionDescription}>{item.description}</span>
            )}
            {item.info && (
              <Tooltip label={item.info} position="right">
                <span
                  className={S.optionInfo}
                  onClick={(event) => event.stopPropagation()}
                >
                  <Icon name="info" size={14} />
                </span>
              </Tooltip>
            )}
            {item.hint && <span className={S.optionHint}>{item.hint}</span>}
            {isSearching && index === highlight && (
              <span className={S.tabHint}>Tab</span>
            )}
          </button>
        </Fragment>
      ))}
    </div>
  );
}

/**
 * A pill part being edited in place, like a filter pill's column or value:
 * the part turns into an input with the same dropdown under it.
 */
export function InlineSuggest({
  placeholder,
  getItems,
  onPick,
  onCancel,
  onBackspaceEmpty,
  initialQuery = "",
  title,
  selectOnFocus = false,
  customDropdown,
  onEnter,
  onText,
}: {
  /** Takes the typed text first, like `=` opening a formula; true if it did. */
  onText?: (value: string) => boolean;
  /** Selects the initial text, so typing replaces it, like a name. */
  selectOnFocus?: boolean;
  /**
   * In place of the options when it returns something, like a histogram for
   * a number; it can set the text. Enter then calls `onEnter`.
   */
  customDropdown?: (
    query: string,
    setQuery: (query: string) => void,
  ) => ReactNode | null;
  onEnter?: (query: string) => void;
  initialQuery?: string;
  title?: string;
  placeholder: string;
  getItems: (query: string) => BarItem[];
  onPick: (item: BarItem) => void;
  /** Escape (true), or a click elsewhere (false). */
  onCancel: (isEscape: boolean) => void;
  onBackspaceEmpty?: () => void;
}) {
  const [query, setQuery] = useState(initialQuery);
  const inputRef = useRef<HTMLInputElement>(null);
  const shift = useAnchorShift(inputRef, () =>
    inputRef.current?.closest<HTMLElement>(`.${S.pill}, .${S.connector}`),
  );
  const custom = customDropdown?.(query, setQuery) ?? null;
  const items = custom == null ? getItems(query) : [];
  const list = useSuggestionList(items, query);
  const pick = (item: BarItem) =>
    item.id.startsWith(DRAFT_PREFIX)
      ? setQuery(item.id.slice(DRAFT_PREFIX.length))
      : onPick(item);

  return (
    <Popover
      opened
      position="bottom-start"
      shadow="md"
      trapFocus={false}
      returnFocus={false}
      offset={{ mainAxis: 6, crossAxis: shift }}
    >
      <Popover.Target>
        <input
          ref={inputRef}
          className={S.input}
          autoFocus
          value={query}
          placeholder={placeholder}
          size={Math.max(query.length, placeholder.length, 1)}
          onChange={(event) => {
            if (!onText?.(event.target.value)) {
              setQuery(event.target.value);
            }
          }}
          onFocus={(event) => selectOnFocus && event.target.select()}
          onBlur={() => onCancel(false)}
          onKeyDown={(event) => {
            if (custom != null && event.key === "Enter") {
              event.preventDefault();
              onEnter?.(query);
              return;
            }
            if (list.handleKeyDown(event, pick)) {
              return;
            }
            if (event.key === "Escape") {
              event.preventDefault();
              onCancel(true);
            } else if (event.key === "Backspace" && query === "") {
              event.preventDefault();
              if (onBackspaceEmpty) {
                onBackspaceEmpty();
              } else {
                onCancel(true);
              }
            }
          }}
        />
      </Popover.Target>
      {custom != null ? (
        <Popover.Dropdown p={0} className={S.dropdown}>
          {custom}
        </Popover.Dropdown>
      ) : (
        <Popover.Dropdown p={0} w={DROPDOWN_WIDTH} className={S.dropdown}>
          <SuggestionList
            items={items}
            highlight={list.highlight}
            isSearching={query.trim() !== ""}
            onHover={list.setHighlight}
            onPick={pick}
            title={title}
          />
        </Popover.Dropdown>
      )}
    </Popover>
  );
}
