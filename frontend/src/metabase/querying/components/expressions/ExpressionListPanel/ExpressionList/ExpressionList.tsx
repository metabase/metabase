import { Fragment } from "react";
import { t } from "ttag";

import { Box, ScrollArea, Stack } from "metabase/ui";

import { FunctionRow } from "../FunctionRow";
import { SnippetRow } from "../SnippetRow";
import type {
  ExpressionListRow,
  ExpressionListSection,
  FunctionRowItem,
  SnippetRowItem,
} from "../utils";

import S from "./ExpressionList.module.css";

type ExpressionListProps = {
  sections: ExpressionListSection[];
  onFunctionOpen: (row: FunctionRowItem) => void;
  onSnippetInsert: (row: SnippetRowItem) => void;
};

export function ExpressionList({
  sections,
  onFunctionOpen,
  onSnippetInsert,
}: ExpressionListProps) {
  return (
    <ScrollArea
      className={S.scrollArea}
      classNames={{ content: S.content }}
      type="hover"
      scrollbars="y"
    >
      {sections.length === 0 && (
        <Box px="xl" c="text-secondary">{t`Didn't find any results`}</Box>
      )}
      {sections.map((section, index) => (
        <Fragment key={section.name}>
          {index > 0 && (
            <Box className={S.divider} h="var(--mantine-spacing-sm)" my="xxl" />
          )}
          <section className={S.section} aria-label={section.name}>
            <h5 className={S.sectionTitle}>{section.name}</h5>
            {section.blocks.map((rows, blockIndex) => (
              <Stack
                key={blockIndex}
                className={S.block}
                gap="1px"
                px={rows[0]?.type === "function" ? "lg" : undefined}
              >
                {rows.map((row) => (
                  <Row
                    key={row.key}
                    row={row}
                    onFunctionOpen={onFunctionOpen}
                    onSnippetInsert={onSnippetInsert}
                  />
                ))}
              </Stack>
            ))}
          </section>
        </Fragment>
      ))}
    </ScrollArea>
  );
}

function Row({
  row,
  onFunctionOpen,
  onSnippetInsert,
}: { row: ExpressionListRow } & Omit<ExpressionListProps, "sections">) {
  if (row.type === "function") {
    return <FunctionRow row={row} onOpen={onFunctionOpen} />;
  }
  return <SnippetRow row={row} onInsert={onSnippetInsert} />;
}
