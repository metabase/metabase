import { useMergedRef } from "@mantine/hooks";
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

import { UNDO_HISTORY_PASSTHROUGH_PROPS } from "metabase/common/undo-history";
import { Box, Combobox, Icon, PillsInput, useCombobox } from "metabase/ui";
import type * as Lib from "metabase-lib";

import { useIsFormulaBarOpen } from "../../../FormulaBar";
import { MatchedLabel } from "../MatchedLabel";
import type { SummaryFormulaInput } from "../SummaryFormulaBar";
import type { SummaryFormulaGenerator } from "../SummaryFormulaGenerator";
import { truncateGenerateErrorMessage } from "../SummaryFormulaGenerator/utils";
import S from "../SummarySidebar.module.css";
import type {
  SummaryField,
  SummaryFieldSection,
  SummaryFunctionItem,
  SummaryWellId,
} from "../types";
import { filterFieldSections, filterFunctionItems } from "../utils";

import {
  CUSTOM_FORMULA_OPTION_VALUE,
  CustomFormulaOption,
} from "./CustomFormulaOption";
import {
  GENERATE_OPTION_VALUE,
  GenerateFormulaOption,
  type GenerateFormulaState,
} from "./GenerateFormulaOption";
import { useWellFieldRef } from "./SummaryWell";
import {
  DROPDOWN_GAP_PX,
  DROPDOWN_MAX_HEIGHT_PX,
  type DropdownFrame,
  getCardFrame,
  getFieldTexts,
  getOptionValue,
} from "./utils";

const FUNCTION_SECTION_KEY = "functions";
const NO_FUNCTION_ITEMS: SummaryFunctionItem[] = [];

type SummaryWellInputProps = {
  wellId: SummaryWellId;
  sections: SummaryFieldSection[];
  /** Offered by name; picking one narrows the typeahead to the columns it takes. */
  functionItems?: SummaryFunctionItem[];
  getFunctionSections?: (
    operator: Lib.AggregationOperator,
  ) => SummaryFieldSection[];
  children?: ReactNode;
  hasItems: boolean;
  autoFocus?: boolean;
  formulaInput?: SummaryFormulaInput;
  formulaGenerator?: SummaryFormulaGenerator;
  onPick: (field: SummaryField) => void;
  onRemoveLast: () => void;
  onFocusChange: (isFocused: boolean, nextFocus: EventTarget | null) => void;
};

export function SummaryWellInput({
  wellId,
  sections,
  functionItems = NO_FUNCTION_ITEMS,
  getFunctionSections,
  children,
  hasItems,
  autoFocus = false,
  formulaInput,
  formulaGenerator,
  onPick,
  onRemoveLast,
  onFocusChange,
}: SummaryWellInputProps) {
  const fieldRef = useRef<HTMLDivElement>(null);
  const inputRef = useRef<HTMLInputElement>(null);
  const mergedInputRef = useMergedRef(inputRef, useWellFieldRef());
  const [dropdownFrame, setDropdownFrame] = useState<DropdownFrame | null>(
    null,
  );
  const combobox = useCombobox({
    onDropdownOpen: () =>
      setDropdownFrame(fieldRef.current && getCardFrame(fieldRef.current)),
    onDropdownClose: () => combobox.resetSelectedOption(),
  });
  const [searchText, setSearchText] = useState("");
  const [pendingFunction, setPendingFunction] =
    useState<SummaryFunctionItem | null>(null);
  const [generateState, setGenerateState] = useState<GenerateFormulaState>({
    status: "idle",
  });
  const isFormulaBarOpen = useIsFormulaBarOpen();
  const formulaBarOpenRef = useLatest(isFormulaBarOpen);
  const isGenerating = generateState.status === "loading";
  const texts = getFieldTexts(wellId, hasItems);
  const placeholder = pendingFunction ? t`Pick a column` : texts.placeholder;
  const noMatches = pendingFunction ? t`No matching columns` : texts.noMatches;

  useEffect(() => {
    if (autoFocus) {
      inputRef.current?.focus();
    }
  }, [autoFocus]);

  const pendingFunctionSections = useMemo(
    () =>
      pendingFunction && getFunctionSections
        ? getFunctionSections(pendingFunction.operator)
        : null,
    [pendingFunction, getFunctionSections],
  );
  const matchingSections = useMemo(
    () => filterFieldSections(pendingFunctionSections ?? sections, searchText),
    [pendingFunctionSections, sections, searchText],
  );
  const matchingFunctions = useMemo(
    () =>
      pendingFunction ? [] : filterFunctionItems(functionItems, searchText),
    [pendingFunction, functionItems, searchText],
  );
  const hasMatches =
    matchingSections.length > 0 || matchingFunctions.length > 0;

  const prompt = searchText.trim();
  const canGenerate =
    formulaGenerator != null &&
    formulaInput != null &&
    pendingFunction == null &&
    !hasMatches &&
    prompt.length > 0 &&
    !prompt.startsWith("=");
  const isGenerateOptionShown =
    canGenerate && formulaGenerator.access === "available";
  const isOtherWellGenerating =
    !isGenerating && formulaGenerator?.isGenerating === true;
  const isGenerateOptionBlocked =
    isGenerateOptionShown && isOtherWellGenerating;

  const comboboxRef = useLatest(combobox);
  useEffect(() => {
    if (
      !combobox.dropdownOpened ||
      (searchText.length === 0 && pendingFunction == null) ||
      isGenerating
    ) {
      return;
    }
    if (isGenerateOptionBlocked) {
      comboboxRef.current.resetSelectedOption();
    } else {
      comboboxRef.current.selectFirstOption();
    }
  }, [
    combobox.dropdownOpened,
    comboboxRef,
    matchingSections,
    matchingFunctions,
    pendingFunction,
    searchText,
    isGenerateOptionShown,
    isGenerateOptionBlocked,
    isGenerating,
  ]);

  const handleGenerate = async () => {
    if (!formulaGenerator || formulaGenerator.isGenerating) {
      return;
    }
    setGenerateState({ status: "loading" });
    const result = await formulaGenerator.generateBasedOnPrompt(wellId, prompt);
    if (result.status === "cancelled") {
      setGenerateState({ status: "idle" });
      return;
    }
    if (result.status === "error") {
      setGenerateState({ status: "error", message: result.message });
      return;
    }
    if (result.status === "invalid" && formulaBarOpenRef.current) {
      const preview = truncateGenerateErrorMessage(result.source);
      setGenerateState({
        status: "error",
        message: t`Invalid generated formula: ${preview}`,
      });
      comboboxRef.current.openDropdown();
      return;
    }
    setGenerateState({ status: "idle" });
    setSearchText("");
    combobox.closeDropdown();
    if (result.status === "invalid" && formulaInput && inputRef.current) {
      // the formula bar shows why it doesn't compile, so it can be fixed there
      formulaInput.start(
        result.source,
        inputRef.current,
        "generated_formula",
        () => {},
        result.name,
      );
    }
  };

  const handleOptionSubmit = (optionValue: string) => {
    if (optionValue === GENERATE_OPTION_VALUE) {
      handleGenerate();
      return;
    }
    const functionItem = matchingFunctions.find(
      (item) => getOptionValue(FUNCTION_SECTION_KEY, item.key) === optionValue,
    );
    if (functionItem) {
      setSearchText("");
      setPendingFunction(functionItem);
      return;
    }
    setSearchText("");
    setPendingFunction(null);
    combobox.closeDropdown();
    if (optionValue === CUSTOM_FORMULA_OPTION_VALUE) {
      if (formulaInput && inputRef.current) {
        formulaInput.start("", inputRef.current, "formula_option", () =>
          setSearchText(""),
        );
      }
      return;
    }
    const item = matchingSections
      .flatMap((section) =>
        section.items.map((item) => ({
          value: getOptionValue(section.key, item.key),
          item,
        })),
      )
      .find((option) => option.value === optionValue);
    if (item) {
      onPick(item.item.field);
    }
  };

  const handleSearchChange = (text: string) => {
    if (formulaInput?.isPending()) {
      setSearchText(text);
      formulaInput.update(text.startsWith("=") ? text.slice(1) : text);
      return;
    }
    if (formulaInput && text.startsWith("=") && inputRef.current) {
      setSearchText(text);
      setPendingFunction(null);
      combobox.closeDropdown();
      formulaInput.start(text.slice(1), inputRef.current, "equals_sign", () =>
        setSearchText(""),
      );
      return;
    }
    setSearchText(text);
    setGenerateState({ status: "idle" });
    if (text.trim().length > 0 || pendingFunction != null) {
      combobox.openDropdown();
    } else {
      combobox.closeDropdown();
    }
  };

  const handleSearchChangeRef = useLatest(handleSearchChange);
  const isFormulaEnabled = formulaInput !== undefined;
  useEffect(() => {
    const input = inputRef.current;
    if (
      isFormulaEnabled &&
      input?.value.startsWith("=") &&
      input === document.activeElement
    ) {
      handleSearchChangeRef.current(input.value);
    }
  }, [isFormulaEnabled, handleSearchChangeRef]);

  const handleKeyDown = (event: KeyboardEvent<HTMLInputElement>) => {
    if (
      pendingFunction != null &&
      searchText.length === 0 &&
      (event.key === "Backspace" || event.key === "Escape")
    ) {
      event.preventDefault();
      setPendingFunction(null);
      combobox.closeDropdown();
      return;
    }
    if (
      event.key === "Backspace" &&
      searchText.length === 0 &&
      hasItems &&
      !formulaInput?.isPending()
    ) {
      event.preventDefault();
      onRemoveLast();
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
        group: S.searchGroup,
        groupLabel: S.searchGroupLabel,
        empty: S.searchEmpty,
      }}
      onOptionSubmit={handleOptionSubmit}
    >
      <Combobox.DropdownTarget>
        <Box ref={fieldRef} className={S.wellField}>
          {children}
          {pendingFunction && (
            <Box
              component="span"
              className={S.wellPendingFunction}
              data-testid="summary-well-pending-function"
            >
              {pendingFunction.name}
            </Box>
          )}
          <Combobox.EventsTarget>
            <PillsInput.Field
              ref={mergedInputRef}
              className={S.wellFieldInput}
              placeholder={placeholder}
              value={searchText}
              readOnly={isGenerating}
              aria-label={texts.label}
              data-testid={`summary-well-input-${wellId}`}
              {...UNDO_HISTORY_PASSTHROUGH_PROPS}
              onChange={(event) =>
                handleSearchChange(event.currentTarget.value)
              }
              onKeyDown={handleKeyDown}
              onFocus={() => onFocusChange(true, null)}
              onBlur={(event) => {
                onFocusChange(false, event.relatedTarget);
                setPendingFunction(null);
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
          {canGenerate ? (
            <GenerateFormulaOption
              wellId={wellId}
              prompt={prompt}
              state={generateState}
              access={formulaGenerator.access}
              isBlocked={isOtherWellGenerating}
              fallback={<Combobox.Empty>{noMatches}</Combobox.Empty>}
            />
          ) : (
            !hasMatches && <Combobox.Empty>{noMatches}</Combobox.Empty>
          )}
          {matchingFunctions.length > 0 && (
            <Combobox.Group label={t`Functions`}>
              {matchingFunctions.map((item) => (
                <Combobox.Option
                  key={item.key}
                  value={getOptionValue(FUNCTION_SECTION_KEY, item.key)}
                >
                  <Icon
                    name="function"
                    className={S.searchOptionIcon}
                    aria-hidden
                  />
                  <Box className={S.searchOptionText}>
                    <MatchedLabel label={item.name} searchText={searchText} />
                  </Box>
                </Combobox.Option>
              ))}
            </Combobox.Group>
          )}
          {matchingSections.map((section) => (
            <Combobox.Group key={section.key} label={section.name}>
              {section.items.map((item) => (
                <Combobox.Option
                  key={item.key}
                  value={getOptionValue(section.key, item.key)}
                >
                  <Icon
                    name={item.icon}
                    className={S.searchOptionIcon}
                    aria-hidden
                  />
                  <Box className={S.searchOptionText}>
                    <MatchedLabel label={item.name} searchText={searchText} />
                  </Box>
                </Combobox.Option>
              ))}
            </Combobox.Group>
          ))}
          {formulaInput && pendingFunction == null && (
            <CustomFormulaOption wellId={wellId} disabled={isGenerating} />
          )}
        </Combobox.Options>
      </Combobox.Dropdown>
    </Combobox>
  );
}
