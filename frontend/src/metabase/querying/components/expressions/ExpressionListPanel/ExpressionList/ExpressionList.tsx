import cx from "classnames";
import { Fragment } from "react";
import { t } from "ttag";

import { ScrollArea } from "metabase/ui";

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
        <div className={S.empty}>{t`Didn't find any results`}</div>
      )}
      {sections.map((section, index) => (
        <Fragment key={section.name}>
          {index > 0 && <div className={S.divider} />}
          <section className={S.section} aria-label={section.name}>
            <h5 className={S.sectionTitle}>{section.name}</h5>
            {section.blocks.map((rows, blockIndex) => (
              <div
                key={blockIndex}
                className={cx(S.block, {
                  [S.functionBlock]: rows[0]?.type === "function",
                })}
              >
                {rows.map((row) => (
                  <Row
                    key={row.key}
                    row={row}
                    onFunctionOpen={onFunctionOpen}
                    onSnippetInsert={onSnippetInsert}
                  />
                ))}
              </div>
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
