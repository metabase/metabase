import {
  type KeyboardEvent,
  type MouseEvent,
  useMemo,
  useRef,
  useState,
} from "react";
import { flushSync } from "react-dom";
import { t } from "ttag";

import {
  getClauseDefinition,
  isClauseSupported,
} from "metabase/querying/expressions";
import {
  Box,
  Flex,
  Icon,
  ScrollArea,
  SegmentedControl,
  Stack,
  TextInput,
} from "metabase/ui";
import type * as Lib from "metabase-lib";

import { ExpressionList } from "./ExpressionList";
import S from "./ExpressionListPanel.module.css";
import { FunctionDetail } from "./FunctionDetail";
import { PanelHeader } from "./PanelHeader";
import { getSnippetTabLabel } from "./content";
import {
  type ExpressionListDatabase,
  type ExpressionListTab,
  type SnippetRowItem,
  getExpressionListSections,
  getSnippetTemplate,
} from "./utils";

type ExpressionListPanelProps = {
  expressionMode: Lib.ExpressionMode;
  database: ExpressionListDatabase;
  reportTimezone?: string;
  initialFunctionName?: Lib.DefinedClauseName;
  onSnippetInsert: (template: string) => void;
  onClose: () => void;
};

export function ExpressionListPanel({
  expressionMode,
  database,
  reportTimezone,
  initialFunctionName,
  onSnippetInsert,
  onClose,
}: ExpressionListPanelProps) {
  const [tab, setTab] = useState<ExpressionListTab>("functions");
  const [search, setSearch] = useState("");
  const [openFunctionName, setOpenFunctionName] = useState(initialFunctionName);

  const sections = useMemo(
    () => getExpressionListSections({ expressionMode, tab, database, search }),
    [expressionMode, tab, database, search],
  );
  const tabs = useMemo(
    () => [
      { value: "functions" as const, label: t`Functions` },
      { value: "snippets" as const, label: getSnippetTabLabel(expressionMode) },
    ],
    [expressionMode],
  );

  const isDetailOpen = openFunctionName !== undefined;
  const searchRef = useRef<HTMLInputElement>(null);
  const backButtonRef = useRef<HTMLButtonElement>(null);

  const openDetail = (name: Lib.DefinedClauseName) => {
    flushSync(() => setOpenFunctionName(name));
    backButtonRef.current?.focus();
  };

  const closeDetail = () => {
    flushSync(() => setOpenFunctionName(undefined));
    searchRef.current?.focus();
  };

  const handleKeyDown = (event: KeyboardEvent<HTMLDivElement>) => {
    // the panel is in the editor's React tree, whose keys would apply or close the formula
    event.stopPropagation();
    if (event.key === "Escape") {
      onClose();
    }
  };

  return (
    <Box
      className={S.panel}
      pos="relative"
      w="22.5rem"
      miw={0}
      h="100%"
      role="complementary"
      aria-label={t`List of expressions`}
      data-testid="expression-list-panel"
      onMouseDown={keepEditorFocus}
      onKeyDown={handleKeyDown}
    >
      {/* the list stays mounted under the details, so going back keeps its scroll position */}
      <Flex
        className={S.page}
        direction="column"
        h="100%"
        aria-hidden={isDetailOpen}
      >
        <PanelHeader title={t`List of expressions`} onClose={onClose} />
        <Stack gap="md" px="xl">
          <TextInput
            ref={searchRef}
            value={search}
            placeholder={t`Search`}
            leftSection={<Icon name="search" size={12} />}
            aria-label={t`Search the list of expressions`}
            autoFocus
            onChange={(event) => setSearch(event.target.value)}
          />
          <SegmentedControl
            data={tabs}
            value={tab}
            fullWidth
            classNames={{ root: S.tabs, label: S.tabLabel }}
            onChange={setTab}
          />
        </Stack>
        <ExpressionList
          sections={sections}
          onFunctionOpen={(row) => openDetail(row.name)}
          onSnippetInsert={(row: SnippetRowItem) =>
            onSnippetInsert(getSnippetTemplate(row.code))
          }
        />
      </Flex>

      {isDetailOpen && (
        <Flex
          className={S.detailPage}
          direction="column"
          pos="absolute"
          inset={0}
          h="100%"
        >
          <PanelHeader
            title={getClauseDefinition(openFunctionName).displayName}
            onBack={closeDetail}
            backButtonRef={backButtonRef}
            onClose={onClose}
          />
          <ScrollArea
            className={S.detailScrollArea}
            type="hover"
            scrollbars="y"
            data-selectable
          >
            <FunctionDetail
              name={openFunctionName}
              database={database}
              reportTimezone={reportTimezone}
              isSupported={isClauseSupported(openFunctionName, database)}
            />
          </ScrollArea>
        </Flex>
      )}
    </Box>
  );
}

/**
 * Keeps the cursor of the formula on a click in the panel, except in the search and in the
 * details, whose text can be selected and copied.
 */
function keepEditorFocus(event: MouseEvent<HTMLDivElement>) {
  const target = event.target;
  const canFocus =
    target instanceof HTMLInputElement ||
    (target instanceof Element && target.closest("[data-selectable]") !== null);
  if (!canFocus) {
    event.preventDefault();
  }
}
