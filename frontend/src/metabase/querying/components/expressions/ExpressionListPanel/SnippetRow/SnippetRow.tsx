import { Icon, UnstyledButton } from "metabase/ui";

import type { SnippetRowItem } from "../utils";

import S from "./SnippetRow.module.css";

type SnippetRowProps = {
  row: SnippetRowItem;
  onInsert: (row: SnippetRowItem) => void;
};

/** A snippet with its description. An unsupported snippet is a disabled button, so it can't be inserted. */
export function SnippetRow({ row, onInsert }: SnippetRowProps) {
  return (
    <UnstyledButton
      className={S.root}
      data-testid="expression-list-snippet"
      disabled={!row.isSupported}
      onClick={() => onInsert(row)}
    >
      <span className={S.header}>
        <span className={S.icon}>
          <Icon name="snippet" className={S.defaultIcon} />
          <Icon name="arrow_left_to_line" className={S.hoverIcon} />
        </span>
        <span className={S.name}>{row.name}</span>
      </span>
      <span className={S.description}>{row.description}</span>
    </UnstyledButton>
  );
}
