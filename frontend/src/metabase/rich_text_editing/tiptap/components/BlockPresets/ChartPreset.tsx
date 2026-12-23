import type { Editor } from "@tiptap/core";
import {
  type KeyboardEvent,
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
} from "react";
import { t } from "ttag";

import { useSelector } from "metabase/redux";
import { useEditorHost } from "metabase/rich_text_editing/tiptap/EditorHost";
import { NewQuestionTypeMenuView } from "metabase/rich_text_editing/tiptap/extensions/Command/NewQuestionTypeMenuView";
import { appendCardEmbed } from "metabase/rich_text_editing/tiptap/extensions/Command/blockCommands";
import type {
  NewQuestionMenuItem,
  NewQuestionModals,
  NewQuestionOption,
} from "metabase/rich_text_editing/tiptap/extensions/Command/types";
import { EntitySearchSection } from "metabase/rich_text_editing/tiptap/extensions/shared/EntitySearchSection";
import { EMBED_SEARCH_MODELS } from "metabase/rich_text_editing/tiptap/extensions/shared/constants";
import { useEntitySuggestions } from "metabase/rich_text_editing/tiptap/extensions/shared/useEntitySuggestions";
import { Box, Center, Icon, Loader, Popover, TextInput } from "metabase/ui";

import { BlockPresetButton } from "./BlockPresetButton";
import S from "./BlockPresets.module.css";
import type { BlockPreset } from "./utils";

type NewQuestionType = NewQuestionOption["value"];

interface ChartPresetProps {
  preset: BlockPreset;
  editor: Editor;
  useNewQuestionOptions: (opts: { enabled: boolean }) => NewQuestionOption[];
  newQuestionModals: NewQuestionModals;
}

/**
 * The chart preset: a button that opens the chart picker of the "/" command
 * menu (recent and found charts, "New chart", "Browse all") and adds the
 * selected chart to the end of the document.
 */
export const ChartPreset = ({
  preset,
  editor,
  useNewQuestionOptions,
  newQuestionModals,
}: ChartPresetProps) => {
  const host = useEditorHost();
  const document = useSelector(host.selectors.getCurrentDocument);

  const [isPicking, setIsPicking] = useState(false);
  const [query, setQuery] = useState("");
  const [isSelectingNewQuestionType, setIsSelectingNewQuestionType] =
    useState(false);
  const [newQuestionType, setNewQuestionType] =
    useState<NewQuestionType | null>(null);
  const [newQuestionTypeIndex, setNewQuestionTypeIndex] = useState(0);
  const newQuestionTypeListRef = useRef<HTMLDivElement>(null);
  const newQuestionOptions = useNewQuestionOptions({ enabled: isPicking });

  const stopPicking = useCallback(() => {
    setIsPicking(false);
    setQuery("");
    setIsSelectingNewQuestionType(false);
    setNewQuestionType(null);
    setNewQuestionTypeIndex(0);
  }, []);

  const handleSelectChart = useCallback(
    (item: { id: number | string }) => {
      appendCardEmbed(editor, item.id);
      if (document) {
        host.analytics.trackAddCard(document);
      }
      stopPicking();
    },
    [editor, host, document, stopPicking],
  );

  const newQuestionMenuItems: NewQuestionMenuItem[] = useMemo(
    () =>
      newQuestionOptions.map((option) => ({
        ...option,
        action: () => setNewQuestionType(option.value),
      })),
    [newQuestionOptions],
  );
  const canCreateNewQuestion = newQuestionMenuItems.length > 0;

  const handleTriggerCreateNewQuestion = useCallback(() => {
    setIsSelectingNewQuestionType(true);
  }, []);

  const {
    menuItems,
    isLoading,
    searchResults,
    selectedIndex,
    modal,
    handlers,
  } = useEntitySuggestions({
    query,
    editor,
    onSelectEntity: handleSelectChart,
    enabled: isPicking,
    searchModels: EMBED_SEARCH_MODELS,
    canFilterSearchModels: false,
    canBrowseAll: true,
    canCreateNewQuestion,
    onTriggerCreateNewQuestion: handleTriggerCreateNewQuestion,
  });

  useEffect(() => {
    if (isSelectingNewQuestionType) {
      newQuestionTypeListRef.current?.focus();
    }
  }, [isSelectingNewQuestionType]);

  const handleModalClose = () => {
    handlers.handleModalClose();
    stopPicking();
  };

  const handleSearchKeyDown = (event: KeyboardEvent<HTMLInputElement>) => {
    if (handlers.onKeyDown({ event: event.nativeEvent })) {
      event.preventDefault();
    }
  };

  const handleNewQuestionTypeKeyDown = (
    event: KeyboardEvent<HTMLDivElement>,
  ) => {
    const itemCount = newQuestionMenuItems.length;
    if (event.key === "ArrowDown") {
      event.preventDefault();
      setNewQuestionTypeIndex((index) => (index + 1) % itemCount);
    } else if (event.key === "ArrowUp") {
      event.preventDefault();
      setNewQuestionTypeIndex((index) => (index - 1 + itemCount) % itemCount);
    } else if (event.key === "Enter") {
      event.preventDefault();
      newQuestionMenuItems[newQuestionTypeIndex]?.action();
    }
  };

  // The modals render inside the dropdown. The dropdown must hide and stay
  // mounted while a modal is open, or the modal closes together with it.
  const isModalOpen = modal !== null || newQuestionType !== null;

  return (
    <Popover
      opened={isPicking && !isModalOpen}
      onChange={(isOpened) => {
        if (!isOpened) {
          stopPicking();
        }
      }}
      position="top-start"
      keepMounted
      trapFocus
    >
      <Popover.Target>
        <BlockPresetButton
          preset={preset}
          aria-haspopup="dialog"
          aria-expanded={isPicking}
          onClick={() => (isPicking ? stopPicking() : setIsPicking(true))}
        />
      </Popover.Target>
      <Popover.Dropdown
        p="sm"
        w="20rem"
        data-testid="block-preset-chart-picker"
      >
        {isPicking && !isSelectingNewQuestionType && (
          <>
            <TextInput
              value={query}
              onChange={(event) => setQuery(event.target.value)}
              onKeyDown={handleSearchKeyDown}
              placeholder={t`Search for a chart…`}
              aria-label={t`Search for a chart`}
              leftSection={<Icon name="search" />}
              mb="sm"
              data-autofocus
            />
            <Box
              className={S.chartPicker}
              role="listbox"
              aria-label={t`Charts`}
            >
              {isLoading ? (
                <Center py="xl">
                  <Loader size="sm" />
                </Center>
              ) : (
                <EntitySearchSection
                  menuItems={menuItems}
                  selectedIndex={selectedIndex}
                  onItemSelect={handlers.selectItem}
                  onItemHover={handlers.hoverHandler}
                  onFooterClick={handlers.openModal}
                  query={query}
                  searchResults={searchResults}
                  modal={modal}
                  viewMode="embedQuestion"
                  onModalSelect={handlers.handleModalSelect}
                  onModalClose={handleModalClose}
                  canBrowseAll
                  canCreateNewQuestion={canCreateNewQuestion}
                  onTriggerCreateNew={handleTriggerCreateNewQuestion}
                />
              )}
            </Box>
          </>
        )}

        {isPicking && isSelectingNewQuestionType && (
          <Box
            ref={newQuestionTypeListRef}
            className={S.chartPicker}
            role="listbox"
            aria-label={t`New chart`}
            tabIndex={-1}
            onKeyDown={handleNewQuestionTypeKeyDown}
          >
            <NewQuestionTypeMenuView
              modals={newQuestionModals}
              menuItems={newQuestionMenuItems}
              selectedIndex={newQuestionTypeIndex}
              setSelectedIndex={setNewQuestionTypeIndex}
              newQuestionType={newQuestionType}
              setNewQuestionType={setNewQuestionType}
              onSave={handlers.onSaveNewQuestion}
              onClose={stopPicking}
            />
          </Box>
        )}
      </Popover.Dropdown>
    </Popover>
  );
};
