import { EditorContent } from "@tiptap/react";
import { match } from "ts-pattern";
import { t } from "ttag";

import { ActionIcon, Flex, Icon, Text, Tooltip } from "metabase/ui";
import { PreventPopoverExitProvider } from "metabase/ui/components/utils/PreventPopoverExit";

import type { FilterBarProps } from "../../types";
import { FilterPopover } from "../FilterPopover/FilterPopover";

import S from "./FilterBar.module.css";
import { FilterBarContext } from "./FilterBarContext";
import { useFilterBarEditor } from "./use-filter-bar-editor";

export const FilterBar = <F,>(props: FilterBarProps<F>) => {
  const {
    editor,
    error,
    hasFilters,
    clear,
    suggestion,
    popoverKeyHandlerRef,
    dismissPopover,
    popoverEditor,
    inlineEditor,
    valuePicker,
    context,
  } = useFilterBarEditor(props);
  const { adapter } = props;

  return (
    <Flex className={S.root} align="center" gap="sm">
      <FilterBarContext.Provider value={context}>
        <EditorContent className={S.editor} editor={editor} />
      </FilterBarContext.Provider>
      {error && (
        <Text size="sm" c="feedback-negative" lh={1}>
          {match(error.code)
            .with("missing-operand", () => t`Expected a filter`)
            .with("empty-parentheses", () => t`Empty parentheses`)
            .with(
              "missing-closing-parenthesis",
              () => t`Missing closing parenthesis`,
            )
            .with(
              "unexpected-closing-parenthesis",
              () => t`Unexpected closing parenthesis`,
            )
            .exhaustive()}
        </Text>
      )}
      <PreventPopoverExitProvider>
        <FilterPopover
          editor={editor}
          adapter={adapter}
          suggestion={suggestion}
          externalEditor={popoverEditor}
          valuePicker={valuePicker}
          keyHandlerRef={popoverKeyHandlerRef}
          onDismiss={dismissPopover}
        />
      </PreventPopoverExitProvider>
      {inlineEditor}
      {hasFilters && (
        <Tooltip label={t`Clear all filters`}>
          <ActionIcon
            my="-xxs"
            size="md"
            variant="subtle"
            aria-label={t`Clear all filters`}
            onClick={clear}
          >
            <Icon name="trash" />
          </ActionIcon>
        </Tooltip>
      )}
    </Flex>
  );
};
