import { useClickOutside } from "@mantine/hooks";
import type { Editor } from "@tiptap/core";
import {
  Fragment,
  type KeyboardEvent,
  type MouseEvent,
  type Ref,
  useState,
} from "react";
import { P, match } from "ts-pattern";
import { t } from "ttag";

import {
  Box,
  Flex,
  Icon,
  Kbd,
  Popover,
  Text,
  useStablePopoverPosition,
} from "metabase/ui";

import {
  type DraftPick,
  type DraftStep,
  type DraftSuggestion,
  findDraftStartingAt,
  getExternalEditorRange,
  getTreeIndexAt,
  readDraft,
} from "../../editor";
import { BOOL_OP_TEXT, PAREN_TEXT } from "../../model";
import type { FilterBarAdapter, KeyHandler } from "../../types";

import { AnchorTarget } from "./AnchorTarget";
import S from "./FilterPopover.module.css";
import { SuggestionList } from "./SuggestionList/SuggestionList";
import type { SuggestionGroup } from "./SuggestionList/utils";
import { getCaretAnchorRect, getRangeRect } from "./anchoring";
import { getColumnSuggestions } from "./columns";
import { getOperatorSuggestions } from "./operators";
import type { ExternalEditorView, ValuePickerView } from "./types";

type PopoverView<F> =
  | ({ type: "externalEditor" } & ExternalEditorView)
  | ({ type: "valuePicker" } & ValuePickerView)
  | {
      type: "suggestionList";
      suggestion: DraftSuggestion<F>;
      step: DraftStep;
      groups: SuggestionGroup<DraftPick<F>>[];
      exact: DraftPick<F> | null;
      selectFirstByDefault: boolean;
    };

const getPopoverView = <F,>({
  adapter,
  suggestion,
  externalEditor,
  valuePicker,
}: FilterPopoverProps<F>): PopoverView<F> | null => {
  if (externalEditor?.content) {
    return { type: "externalEditor", ...externalEditor };
  } else if (valuePicker) {
    return { type: "valuePicker", ...valuePicker };
  }

  if (!suggestion) {
    return null;
  }

  const { editor, range, query } = suggestion;
  const { doc } = editor.state;
  const draft = findDraftStartingAt(doc, range.from);
  const draftState = draft ? readDraft(draft) : null;
  const list = match(draftState)
    .with(P.union(null, { step: "column" }), (state) =>
      getColumnSuggestions(
        adapter.tree(getTreeIndexAt(doc, range.from)).columnGroups(),
        query,
        state?.column?.column,
      ),
    )
    .with(
      { step: "operator", column: P.nonNullable },
      ({ column: { column, targetTree }, operator }) =>
        getOperatorSuggestions<F>(
          adapter.tree(targetTree).operators(column),
          query,
          operator?.operator,
        ),
    )
    .otherwise(() => null);
  if (!list || list.groups.length === 0) {
    return null;
  }
  // An edited part is kept, not replaced by the first suggestion, until user types
  const isEditedPart = Boolean(draftState?.edited);
  return {
    type: "suggestionList",
    suggestion,
    ...list,
    selectFirstByDefault: list.step === "operator" && !isEditedPart,
  };
};

type FilterPopoverProps<F> = {
  editor: Editor;
  adapter: FilterBarAdapter<F>;
  suggestion: DraftSuggestion<F> | null;
  externalEditor: ExternalEditorView | null;
  valuePicker: ValuePickerView | null;
  keyHandlerRef: Ref<KeyHandler>;
  /** Closes the external editor or the focused value picker; refocus: give the focus back to the Bar */
  onDismiss: (options: { refocus: boolean }) => void;
};

export const FilterPopover = <F,>(props: FilterPopoverProps<F>) => {
  const { editor, adapter, keyHandlerRef, onDismiss } = props;
  const PopoverContext = adapter.PopoverContext ?? Fragment;
  const view = getPopoverView(props);
  const isFocusedPicker = view?.type === "valuePicker" && view.ownsFocus;
  const [dropdown, setDropdown] = useState<HTMLDivElement | null>(null);
  const stablePosition = useStablePopoverPosition("bottom-start");

  // we can't use Popover's onClickOutside here, because we have to tell apart
  // clicks on the bar from other outside clicks
  useClickOutside(
    (event: Event) => {
      const isInBar = event.composedPath().includes(editor.view.dom);
      if (view?.type === "externalEditor") {
        if (!isInBar && !isOwnedByEditor(event.target)) {
          onDismiss({ refocus: false });
        }
      } else if (isFocusedPicker && !isInBar) {
        onDismiss({ refocus: false });
      }
    },
    null,
    [dropdown],
  );

  const handleDropdownKeyDown = (event: KeyboardEvent) => {
    // an Escape can come through React from a portal of the editor, e.g. its dialog
    const isInDropdown =
      event.target instanceof Node && Boolean(dropdown?.contains(event.target));
    if (event.key === "Escape" && !event.defaultPrevented && isInDropdown) {
      onDismiss({ refocus: true });
    }
  };

  const handlePickerMouseDown = (event: MouseEvent) => {
    if (!isFocusedPicker) {
      event.preventDefault();
    }
  };

  return (
    <Popover
      opened={view !== null}
      position={stablePosition.position}
      middlewares={stablePosition.middlewares}
      onClose={stablePosition.onClose}
      offset={{ mainAxis: 8, crossAxis: -8 }}
      trapFocus={isFocusedPicker}
      returnFocus={false}
      closeOnClickOutside={false}
      closeOnEscape={false}
    >
      <Popover.Target>
        <AnchorTarget
          getRect={() =>
            match(view)
              .with({ type: "externalEditor" }, () => {
                // read on each measure: the edited pill can be gone since the last render
                const range = getExternalEditorRange(editor.state);
                return range
                  ? getRangeRect(editor, range)
                  : editor.view.dom.getBoundingClientRect();
              })
              .with({ type: "valuePicker" }, { type: "suggestionList" }, () =>
                getCaretAnchorRect(editor),
              )
              .with(null, () => null)
              .exhaustive()
          }
        />
      </Popover.Target>
      <Popover.Dropdown
        ref={setDropdown}
        className={S.dropdown}
        p={0}
        aria-label={
          view?.type === "externalEditor" ? t`Filter editor` : undefined
        }
        onKeyDown={handleDropdownKeyDown}
      >
        <PopoverContext>
          {match(view)
            .with({ type: "externalEditor" }, ({ content }) => content)
            .with({ type: "valuePicker" }, ({ content }) => (
              <Box
                className={S.valuePicker}
                onMouseDown={handlePickerMouseDown}
              >
                {content}
              </Box>
            ))
            .with(
              { type: "suggestionList" },
              ({ suggestion, step, groups, exact, selectFirstByDefault }) => (
                <SuggestionList
                  key={step}
                  groups={groups}
                  query={suggestion.query}
                  exact={exact}
                  keys={keyHandlerRef}
                  footer={step === "column" && <LogicOperatorsFooter />}
                  selectFirstByDefault={selectFirstByDefault}
                  onPick={suggestion.pick}
                />
              ),
            )
            .with(null, () => null)
            .exhaustive()}
        </PopoverContext>
      </Popover.Dropdown>
    </Popover>
  );
};

/** Presses on the editor's own portals, like its suggestions or dialogs, belong to it */
const isOwnedByEditor = (target: EventTarget | null) =>
  target instanceof Element &&
  target.closest('[data-ignore-editor-clicks="true"], [role="dialog"]') !==
    null;

const LOGIC_OPERATORS = [
  ...Object.values(BOOL_OP_TEXT),
  ...Object.values(PAREN_TEXT),
];

const LogicOperatorsFooter = () => (
  <Flex align="center" justify="space-between" py="sm" px="xl">
    <Flex align="center" gap="sm" c="text-secondary">
      <Icon name="info" size={12} />
      <Text fz="sm" lh={1.15} c="inherit">
        {t`Logic operators available`}
      </Text>
    </Flex>
    <Flex align="center" gap="3px">
      {LOGIC_OPERATORS.map((operator, index) => (
        <Flex key={operator} align="flex-end">
          <Kbd fz="sm" c="text-primary" tt="uppercase">
            {operator}
          </Kbd>
          {index < LOGIC_OPERATORS.length - 1 && (
            <Text fz="sm" lh={1.15} c="text-secondary">
              ,
            </Text>
          )}
        </Flex>
      ))}
    </Flex>
  </Flex>
);
