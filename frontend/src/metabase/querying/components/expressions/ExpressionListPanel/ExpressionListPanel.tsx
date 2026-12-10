import { type KeyboardEvent, type MouseEvent, useMemo, useState } from "react";
import { t } from "ttag";

import { getClauseDefinition } from "metabase/querying/expressions";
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
import type { Database } from "metabase-types/api";

import { ExpressionList } from "./ExpressionList";
import S from "./ExpressionListPanel.module.css";
import { FunctionDetail } from "./FunctionDetail";
import { PanelHeader } from "./PanelHeader";
import {
  type ExpressionListTab,
  type SnippetRowItem,
  getExpressionListSections,
  isFunctionSupported,
} from "./utils";

export type ExpressionListPanelProps = {
  database: Pick<Database, "engine" | "features"> | undefined;
  reportTimezone?: string;
  initialFunctionName?: Lib.DefinedClauseName;
  onSnippetInsert: (code: string) => void;
  onClose: () => void;
};

export function ExpressionListPanel({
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
    () => getExpressionListSections({ tab, database, search }),
    [tab, database, search],
  );
  const tabs = useMemo(
    () => [
      { value: "functions" as const, label: t`Functions` },
      { value: "snippets" as const, label: t`Snippets` },
    ],
    [],
  );

  const isDetailOpen = openFunctionName !== undefined && database !== undefined;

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
          onFunctionOpen={(row) => setOpenFunctionName(row.name)}
          onSnippetInsert={(row: SnippetRowItem) => onSnippetInsert(row.code)}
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
            onBack={() => setOpenFunctionName(undefined)}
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
              isSupported={isFunctionSupported(database, openFunctionName)}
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
