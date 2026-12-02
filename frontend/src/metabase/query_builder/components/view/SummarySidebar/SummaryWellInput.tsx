import {
  type KeyboardEvent,
  type ReactNode,
  useEffect,
  useMemo,
  useRef,
  useState,
} from "react";
import { useLatest } from "react-use";
import { t } from "ttag";
import _ from "underscore";

import { getColumnIcon } from "metabase/common/utils/columns";
import { hasFeature } from "metabase/databases";
import { useSuggestSummaryFormulaMutation } from "metabase/metabot/api";
import {
  Box,
  Combobox,
  Icon,
  Kbd,
  Loader,
  PillsInput,
  Text,
  useCombobox,
} from "metabase/ui";
import * as Lib from "metabase-lib";
import type { Database, IconName } from "metabase-types/api";

import { MatchedLabel } from "./MatchedLabel";
import S from "./SummarySidebar.module.css";
import { getFormulaRequest } from "./ai-formula";
import type { SummaryBase, SummaryDefinition, SummaryWellId } from "./types";
import {
  addCountValue,
  addExpressionDimension,
  addExpressionValue,
  addMetricValue,
  compileFormula,
  dropOnWell,
  getAvailableMetrics,
  getColumnLabel,
  getColumnOperatorOptions,
  getColumnSections,
  getDefaultFormulaName,
  getItemKey,
  getMetricLabel,
  removeItem,
} from "./utils";

const FORMULA_PREFIX = "=";
const FORMULA_OPTION_VALUE = "formula";
const GENERATE_OPTION_VALUE = "generate";
const DROPDOWN_GAP_PX = 4;
const DROPDOWN_MAX_HEIGHT_PX = 320;

/** Where the typeahead sits relative to its field, so it lines up with the well card instead. */
type DropdownFrame = {
  position: "bottom-start" | "top-start";
  width: number;
  offset: { mainAxis: number; crossAxis: number };
};

/**
 * Opens below the card, or above it when there's more room there. The side is picked here rather
 * than by flipping, because the offset that clears the card differs per side.
 * The card is the field's parent; `null` if the field isn't mounted in one.
 */
function getCardFrame(field: HTMLElement): DropdownFrame | null {
  const card = field.parentElement;
  if (card == null) {
    return null;
  }
  const fieldRect = field.getBoundingClientRect();
  const cardRect = card.getBoundingClientRect();
  const spaceBelow = window.innerHeight - cardRect.bottom;
  const isBelow =
    spaceBelow >= DROPDOWN_MAX_HEIGHT_PX || spaceBelow >= cardRect.top;
  return {
    position: isBelow ? "bottom-start" : "top-start",
    width: cardRect.width,
    offset: {
      mainAxis:
        (isBelow
          ? cardRect.bottom - fieldRect.bottom
          : fieldRect.top - cardRect.top) + DROPDOWN_GAP_PX,
      crossAxis: cardRect.left - fieldRect.left,
    },
  };
}

/**
 * Keys typed right after `=` land in the well's field until the formula bar's editor mounts and
 * takes focus. While `isPending()`, the field hands them to `insert` instead of searching with them.
 */
export type PendingFormulaInput = {
  isPending: () => boolean;
  insert: (text: string) => void;
};

type SummarySearchOption = {
  value: string;
  label: string;
  icon: IconName;
  description?: string;
  group: string;
  apply: (definition: SummaryDefinition) => SummaryDefinition;
};

function getSearchOptions(
  base: SummaryBase,
  wellId: SummaryWellId,
  searchText: string,
  hasColumnValues: boolean,
): SummarySearchOption[] {
  const getColumnOptions = (canPick: (column: Lib.ColumnMetadata) => boolean) =>
    getColumnSections(base, searchText).flatMap((section) =>
      section.columns.filter(canPick).map((column): SummarySearchOption => {
        const label = getColumnLabel(base, column);
        return {
          value: getItemKey(base, column),
          label,
          icon: getColumnIcon(column),
          group: section.name,
          apply: (definition: SummaryDefinition) =>
            dropOnWell(
              base,
              definition,
              { kind: "column", column, label },
              wellId,
            ),
        };
      }),
    );
  if (wellId !== "values") {
    return getColumnOptions(() => true);
  }
  // PROTOTYPE: a column picked as a value gets its default calculation, as when it's dragged in
  const columnOptions = hasColumnValues
    ? getColumnOptions(
        (column) => getColumnOperatorOptions(base, column).length > 0,
      )
    : [];

  const metricOptions = getAvailableMetrics(base, searchText).map(
    (metric): SummarySearchOption => ({
      value: getItemKey(base, metric),
      label: getMetricLabel(base, metric),
      icon: "metric",
      description: Lib.displayInfo(base.query, base.stageIndex, metric)
        .description,
      group: t`Associated metrics`,
      apply: (definition: SummaryDefinition) =>
        addMetricValue(base, definition, metric),
    }),
  );
  const countLabel = t`Count of rows`;
  const hasCountOption = countLabel
    .toLowerCase()
    .includes(searchText.trim().toLowerCase());
  return hasCountOption
    ? [
        ...metricOptions,
        {
          value: "count",
          label: countLabel,
          icon: "sum",
          group: t`Basic`,
          apply: addCountValue,
        },
        ...columnOptions,
      ]
    : [...metricOptions, ...columnOptions];
}

function getSearchPlaceholder({
  isValues,
  hasItems,
  showsFieldsOnFocus,
}: {
  isValues: boolean;
  hasItems: boolean;
  showsFieldsOnFocus: boolean;
}) {
  if (hasItems) {
    return isValues ? t`Add a value…` : t`Add a column…`;
  }
  if (showsFieldsOnFocus) {
    return isValues ? t`Type a metric or column` : t`Type a column`;
  }
  // the half-width wells have no room for the "= for a formula" hint; typing = still starts one
  return isValues ? t`Drag or type a metric` : t`Drag or type a column`;
}

type SummaryWellInputProps = {
  base: SummaryBase;
  database: Database | undefined;
  wellId: SummaryWellId;
  definition: SummaryDefinition;
  /** The well's chips, laid out inline before the field. */
  children: ReactNode;
  onChange: (definition: SummaryDefinition) => void;
  /** Opens a new formula for this well in the formula bar, from `=`, Custom, or an AI draft that doesn't compile. */
  onStartFormula: (source: string, name?: string) => void;
  formulaInput: PendingFormulaInput;
  /** Shift+Tab out of the field; returns whether it moved focus, so the browser shouldn't. */
  onShiftTab: () => boolean;
  /**
   * PROTOTYPE: the typeahead opens as soon as the field has focus and lists every field, in place
   * of a field list beside the wells; Values lists columns too.
   */
  showsFieldsOnFocus?: boolean;
};

/** Where the AI draft for the typed text is: not asked for, on its way, or failed with a message. */
type GenerateState =
  | { status: "idle" }
  | { status: "loading" }
  | { status: "error"; message: string };

/**
 * A well's field: its chips followed by a typeahead that finds metrics (Values) or columns
 * (Rows, Columns) by name. Typing `=` hands off to the formula bar for custom aggregations and
 * custom columns.
 */
export function SummaryWellInput({
  base,
  database,
  wellId,
  definition,
  children,
  onChange,
  onStartFormula,
  formulaInput,
  onShiftTab,
  showsFieldsOnFocus = false,
}: SummaryWellInputProps) {
  const [suggestFormula] = useSuggestSummaryFormulaMutation();
  const [generateState, setGenerateState] = useState<GenerateState>({
    status: "idle",
  });
  const fieldRef = useRef<HTMLDivElement>(null);
  const [dropdownFrame, setDropdownFrame] = useState<DropdownFrame | null>(
    null,
  );
  const combobox = useCombobox({
    onDropdownOpen: () =>
      setDropdownFrame(fieldRef.current && getCardFrame(fieldRef.current)),
    onDropdownClose: () => combobox.resetSelectedOption(),
  });
  const [searchText, setSearchText] = useState("");
  const isValues = wellId === "values";
  const expressionMode = isValues ? "aggregation" : "expression";
  const canWriteFormula =
    database != null &&
    hasFeature(database, isValues ? "expression-aggregations" : "expressions");

  const options = useMemo(
    () => getSearchOptions(base, wellId, searchText, showsFieldsOnFocus),
    [base, wellId, searchText, showsFieldsOnFocus],
  );
  // highlight the best match once the filtered options render, so Enter picks it
  // rather than whatever sat first in the previous list; a failed AI draft re-enables Generate, so Enter retries
  const comboboxRef = useLatest(combobox);
  useEffect(() => {
    if (searchText.length > 0) {
      comboboxRef.current.selectFirstOption();
    }
  }, [comboboxRef, options, searchText, generateState]);

  const optionGroups = useMemo(
    () => Object.entries(_.groupBy(options, (option) => option.group)),
    [options],
  );

  // text nothing matches by name is a description, so Enter asks AI to write the formula
  const canGenerate =
    canWriteFormula && options.length === 0 && searchText.trim().length > 0;
  const isGenerating = generateState.status === "loading";
  const generateHint = isValues
    ? t`Write it as an aggregation with AI`
    : t`Write it as a custom column with AI`;

  const wellItems =
    wellId === "values" ? definition.values : definition[wellId];
  const searchPlaceholder = getSearchPlaceholder({
    isValues,
    hasItems: wellItems.length > 0,
    showsFieldsOnFocus,
  });

  const handleGenerate = async () => {
    const prompt = searchText.trim();
    setGenerateState({ status: "loading" });
    const { data } = await suggestFormula(
      getFormulaRequest(base, prompt, expressionMode),
    );
    const source = data?.expression;
    if (source == null) {
      setGenerateState({
        status: "error",
        message: data?.error ?? t`Couldn't generate a formula. Try again.`,
      });
      return;
    }

    const name = data?.name ?? "";
    const { error, expressionClause } = compileFormula(
      base,
      database,
      expressionMode,
      source,
    );
    setGenerateState({ status: "idle" });
    setSearchText("");
    combobox.closeDropdown();
    if (error != null || expressionClause == null) {
      // a draft that doesn't compile opens in the formula editor, where its error shows
      onStartFormula(source, name);
      return;
    }
    const expression = {
      name: name || getDefaultFormulaName(source),
      clause: expressionClause,
    };
    onChange(
      isValues
        ? addExpressionValue(definition, expression)
        : addExpressionDimension(definition, wellId, expression),
    );
  };

  const handleOptionSubmit = (optionValue: string) => {
    if (optionValue === GENERATE_OPTION_VALUE) {
      handleGenerate();
      return;
    }
    setSearchText("");
    combobox.closeDropdown();
    if (optionValue === FORMULA_OPTION_VALUE) {
      onStartFormula("");
      return;
    }
    const option = options.find(({ value }) => value === optionValue);
    if (option) {
      onChange(option.apply(definition));
    }
  };

  // the typeahead waits for the first character, so focusing a well doesn't cover the wells below
  const handleSearchChange = (text: string) => {
    if (formulaInput.isPending()) {
      setSearchText("");
      formulaInput.insert(text);
      return;
    }
    if (canWriteFormula && text.startsWith(FORMULA_PREFIX)) {
      setSearchText("");
      combobox.closeDropdown();
      onStartFormula(text.slice(FORMULA_PREFIX.length));
      return;
    }
    setSearchText(text);
    setGenerateState({ status: "idle" });
    if (text.trim().length > 0 || showsFieldsOnFocus) {
      combobox.openDropdown();
    } else {
      combobox.closeDropdown();
    }
  };

  // like any pills input, Backspace in an empty field takes off the last chip
  const handleKeyDown = (event: KeyboardEvent<HTMLInputElement>) => {
    if (
      event.key === "Tab" &&
      event.shiftKey &&
      !formulaInput.isPending() &&
      onShiftTab()
    ) {
      event.preventDefault();
      combobox.closeDropdown();
      return;
    }
    const lastItem = wellItems[wellItems.length - 1];
    if (
      event.key === "Backspace" &&
      searchText.length === 0 &&
      lastItem &&
      !formulaInput.isPending()
    ) {
      event.preventDefault();
      onChange(removeItem(definition, lastItem.id));
    }
  };

  return (
    <Combobox
      store={combobox}
      position={dropdownFrame?.position ?? "bottom-start"}
      middlewares={{ flip: dropdownFrame == null, shift: true }}
      width={dropdownFrame?.width ?? "target"}
      offset={dropdownFrame?.offset ?? DROPDOWN_GAP_PX}
      radius="md"
      shadow="sm_outline"
      classNames={{
        dropdown: S.searchDropdown,
        options: S.searchOptions,
        option: S.searchOption,
        groupLabel: S.searchGroupLabel,
        empty: S.searchEmpty,
      }}
      onOptionSubmit={handleOptionSubmit}
    >
      <Combobox.DropdownTarget>
        <Box ref={fieldRef} className={S.wellField}>
          {children}
          <Combobox.EventsTarget>
            <PillsInput.Field
              className={S.wellFieldInput}
              placeholder={searchPlaceholder}
              value={searchText}
              readOnly={isGenerating}
              aria-label={
                isValues ? t`Add a value by name` : t`Add a grouping by name`
              }
              data-testid={`summary-well-input-${wellId}`}
              data-well-field={wellId}
              onChange={(event) =>
                handleSearchChange(event.currentTarget.value)
              }
              onKeyDown={handleKeyDown}
              onFocus={() => showsFieldsOnFocus && combobox.openDropdown()}
              onClick={() => showsFieldsOnFocus && combobox.openDropdown()}
              onBlur={() => {
                if (!isGenerating) {
                  combobox.closeDropdown();
                }
              }}
            />
          </Combobox.EventsTarget>
        </Box>
      </Combobox.DropdownTarget>
      <Combobox.Dropdown>
        <Combobox.Options
          mah={DROPDOWN_MAX_HEIGHT_PX}
          style={{ overflowY: "auto" }}
        >
          {options.length === 0 && !canGenerate && (
            <Combobox.Empty>
              {isValues ? t`No matching metrics` : t`No matching columns`}
            </Combobox.Empty>
          )}
          {canGenerate && (
            <Combobox.Group label={t`AI`}>
              <Combobox.Option
                value={GENERATE_OPTION_VALUE}
                disabled={isGenerating}
                className={S.generateOption}
              >
                {isGenerating ? (
                  <Loader size="xs" className={S.searchOptionIcon} />
                ) : (
                  <Icon
                    name="sparkles"
                    className={S.searchOptionIcon}
                    aria-hidden
                  />
                )}
                <Box className={S.searchOptionText}>
                  <Text className={S.generateOptionLabel}>
                    {isGenerating
                      ? t`Generating “${searchText.trim()}”…`
                      : t`Generate “${searchText.trim()}”`}
                  </Text>
                  <Text className={S.searchOptionDescription}>
                    {generateState.status === "error"
                      ? generateState.message
                      : generateHint}
                  </Text>
                </Box>
                {!isGenerating && <Kbd>{"↵"}</Kbd>}
              </Combobox.Option>
            </Combobox.Group>
          )}
          {optionGroups.map(([group, groupOptions]) => (
            <Combobox.Group key={group} label={group}>
              {groupOptions.map((option) => (
                <Combobox.Option key={option.value} value={option.value}>
                  <Icon
                    name={option.icon}
                    className={S.searchOptionIcon}
                    aria-hidden
                  />
                  <Box className={S.searchOptionText}>
                    <MatchedLabel label={option.label} query={searchText} />
                    {option.description && (
                      <Text className={S.searchOptionDescription} truncate>
                        {option.description}
                      </Text>
                    )}
                  </Box>
                </Combobox.Option>
              ))}
            </Combobox.Group>
          ))}
          {canWriteFormula && (
            <Combobox.Group label={t`Formula`}>
              <Combobox.Option value={FORMULA_OPTION_VALUE}>
                <Icon
                  name="function"
                  className={S.searchOptionIcon}
                  aria-hidden
                />
                <Box className={S.searchOptionText}>
                  {isValues ? t`Custom aggregation` : t`Custom column`}
                </Box>
                <Kbd>{FORMULA_PREFIX}</Kbd>
              </Combobox.Option>
            </Combobox.Group>
          )}
        </Combobox.Options>
      </Combobox.Dropdown>
    </Combobox>
  );
}
