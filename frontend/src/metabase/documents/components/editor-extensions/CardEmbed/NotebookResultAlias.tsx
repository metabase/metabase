import cx from "classnames";
import { useState } from "react";
import { t } from "ttag";

import { formatResultReference } from "metabase/common/notebook-results";
import { EDITOR_STYLE_BOUNDARY_CLASS } from "metabase/rich_text_editing/tiptap/extensions/shared/constants";
import { Code, Tooltip, UnstyledButton } from "metabase/ui";

import S from "./NotebookResultAlias.module.css";

const COPIED_FEEDBACK_MS = 1500;

/** The name other queries in the document use to build on this chart. */
export const NotebookResultAlias = ({ alias }: { alias: string }) => {
  const [isCopied, setIsCopied] = useState(false);

  const handleClick = async () => {
    await navigator.clipboard?.writeText(formatResultReference(alias));
    setIsCopied(true);
    setTimeout(() => setIsCopied(false), COPIED_FEEDBACK_MS);
  };

  return (
    <Tooltip
      label={isCopied ? t`Copied` : t`Copy a reference to use in SQL`}
      position="bottom-start"
    >
      <UnstyledButton
        // Keeps the document's inline code styles off the design-system Code
        className={cx(S.alias, EDITOR_STYLE_BOUNDARY_CLASS)}
        contentEditable={false}
        data-testid="notebook-result-alias"
        onClick={handleClick}
        onMouseDown={(event) => event.stopPropagation()}
      >
        <Code>{alias}</Code>
      </UnstyledButton>
    </Tooltip>
  );
};
