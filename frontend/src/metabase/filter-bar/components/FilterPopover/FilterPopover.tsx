import type { Editor } from "@tiptap/core";
import type { ReactNode, Ref } from "react";
import { P, match } from "ts-pattern";
import { t } from "ttag";

import { Box, Flex, Icon, Kbd, Popover, Text } from "metabase/ui";

import {
  type DraftPick,
  type DraftState,
  type DraftStep,
  type DraftSuggestion,
  findDraftStartingAt,
  getStageAt,
  readDraft,
} from "../../editor";
import { BOOL_OP_TEXT, PAREN_TEXT } from "../../model";
import type { FilterBarAdapter, KeyHandler } from "../../types";

import { AnchorTarget } from "./AnchorTarget";
import { SuggestionList } from "./SuggestionList/SuggestionList";
import type { SuggestionGroup } from "./SuggestionList/utils";
import { getCaretAnchorRect, getPillRectAt } from "./anchoring";
import { getColumnSuggestions } from "./columns";
import { getOperatorSuggestions } from "./operators";
import type { ExternalEditorView } from "./types";

type DraftListView<F> = {
  step: DraftStep;
  groups: SuggestionGroup<DraftPick<F>>[];
  exact: DraftPick<F> | null;
};

const NEW_DRAFT: Pick<DraftState, "step" | "column"> = {
  step: "column",
  column: null,
};

const getDraftListView = <F,>(
  adapter: FilterBarAdapter<F>,
  { editor, range, query }: DraftSuggestion<F>,
): DraftListView<F> | null => {
  const { doc } = editor.state;
  const draft = findDraftStartingAt(doc, range.from);
  const view = match(draft ? readDraft(draft) : NEW_DRAFT)
    .with(
      { step: "column" },
      (): DraftListView<F> =>
        getColumnSuggestions(
          adapter.stage(getStageAt(doc, range.from)).columnGroups(),
          query,
        ),
    )
    .with(
      { step: "operator", column: P.nonNullable },
      ({ column: { column, targetStage } }): DraftListView<F> =>
        getOperatorSuggestions(
          adapter.stage(targetStage).operators(column),
          query,
        ),
    )
    .otherwise(() => null);
  return view && view.groups.length > 0 ? view : null;
};

type PopoverView<F> =
  | { type: "externalEditor"; pos: number; content: ReactNode }
  | { type: "valuePicker"; content: ReactNode }
  | {
      type: "suggestionList";
      suggestion: DraftSuggestion<F>;
      listView: DraftListView<F>;
    };

const getPopoverView = <F,>({
  adapter,
  suggestion,
  externalEditor,
  valuePicker,
}: FilterPopoverProps<F>): PopoverView<F> | null => {
  if (externalEditor?.content) {
    return { type: "externalEditor", ...externalEditor };
  }
  if (valuePicker) {
    return { type: "valuePicker", content: valuePicker };
  }
  const listView = suggestion ? getDraftListView(adapter, suggestion) : null;
  if (suggestion && listView) {
    return { type: "suggestionList", suggestion, listView };
  }
  return null;
};

type FilterPopoverProps<F> = {
  editor: Editor;
  adapter: FilterBarAdapter<F>;
  suggestion: DraftSuggestion<F> | null;
  externalEditor: ExternalEditorView | null;
  valuePicker: ReactNode;
  listKeys: Ref<KeyHandler>;
  onDismiss: () => void;
};

export const FilterPopover = <F,>(props: FilterPopoverProps<F>) => {
  const { editor, listKeys, onDismiss } = props;
  const view = getPopoverView(props);

  return (
    <Popover
      opened={view !== null}
      position="bottom-start"
      offset={{ mainAxis: 8, crossAxis: -8 }}
      trapFocus={false}
      returnFocus={false}
      onDismiss={onDismiss}
    >
      <Popover.Target>
        <AnchorTarget
          getRect={() =>
            match(view)
              .with({ type: "externalEditor" }, ({ pos }) =>
                getPillRectAt(editor, pos),
              )
              .with({ type: "valuePicker" }, { type: "suggestionList" }, () =>
                getCaretAnchorRect(editor),
              )
              .with(null, () => null)
              .exhaustive()
          }
        />
      </Popover.Target>
      <Popover.Dropdown p={0}>
        {match(view)
          .with({ type: "externalEditor" }, ({ content }) => content)
          .with({ type: "valuePicker" }, ({ content }) => (
            <Box onMouseDown={(event) => event.preventDefault()}>{content}</Box>
          ))
          .with({ type: "suggestionList" }, ({ suggestion, listView }) => (
            <SuggestionList
              key={listView.step}
              groups={listView.groups}
              query={suggestion.query}
              exact={listView.exact}
              keys={listKeys}
              footer={listView.step === "column" && <LogicOperatorsFooter />}
              onPick={suggestion.pick}
            />
          ))
          .with(null, () => null)
          .exhaustive()}
      </Popover.Dropdown>
    </Popover>
  );
};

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
