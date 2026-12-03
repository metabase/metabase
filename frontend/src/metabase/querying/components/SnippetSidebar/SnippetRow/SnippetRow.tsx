import cx from "classnames";
import { useState } from "react";
import { t } from "ttag";

import { useUpdateSnippetMutation } from "metabase/api";
import { Markdown } from "metabase/common/components/Markdown";
import CS from "metabase/css/core/index.css";
import { Button, Flex, Icon, Text, UnstyledButton } from "metabase/ui";
import type { NativeQuerySnippet } from "metabase-types/api";

import SnippetRowS from "./SnippetRow.module.css";

interface SnippetRowProps {
  item: NativeQuerySnippet;
  // absent in the archived snippets view
  insertSnippet?: (snippet: NativeQuerySnippet) => void;
  setModalSnippet?: (snippet: NativeQuerySnippet) => void;
  canWrite: boolean;
}

export function SnippetRow({
  item: snippet,
  insertSnippet,
  setModalSnippet,
  canWrite,
}: SnippetRowProps) {
  const [isOpen, setIsOpen] = useState(false);
  const [updateSnippet] = useUpdateSnippetMutation();

  const { description, content } = snippet;
  const insert = !snippet.archived && insertSnippet;
  const toggleDetails = () => setIsOpen((open) => !open);
  const snippetName = (
    <Flex
      component="span"
      align="center"
      miw={0}
      className={SnippetRowS.SnippetContent}
    >
      <Icon
        name="snippet"
        aria-hidden
        className={cx(
          CS.hoverChildHidden,
          CS.textSecondary,
          SnippetRowS.SnippetIcon,
        )}
      />
      <Icon
        name={insert ? "arrow_left_to_line" : "snippet"}
        aria-hidden
        className={cx(CS.hoverChild, SnippetRowS.SnippetIcon)}
      />
      <Text
        component="span"
        fz="inherit"
        lh="inherit"
        truncate
        title={snippet.name}
        className={CS.ml1}
      >
        {snippet.name}
      </Text>
    </Flex>
  );

  return (
    <div
      className={cx(
        { [CS.borderTransparent]: !isOpen },
        CS.borderBottom,
        CS.borderTop,
      )}
    >
      <Flex
        className={cx(
          CS.bgLightHover,
          CS.textBold,
          CS.hoverParent,
          CS.hoverDisplay,
        )}
        miw={0}
      >
        {insert && (
          <UnstyledButton
            miw={0}
            className={cx(CS.py2, CS.pl3)}
            onClick={() => insert(snippet)}
          >
            {snippetName}
          </UnstyledButton>
        )}
        <UnstyledButton
          className={cx(CS.flex, CS.alignCenter, CS.py2, CS.px3, {
            [CS.justifyEnd]: insert,
            [CS.justifyBetween]: !insert,
          })}
          style={{ flex: 1 }}
          aria-label={insert ? t`Details for ${snippet.name}` : undefined}
          aria-expanded={isOpen}
          onClick={toggleDetails}
        >
          {!insert && snippetName}
          <Icon
            name={isOpen ? "chevronup" : "chevrondown"}
            aria-hidden
            className={SnippetRowS.SnippetIcon}
          />
        </UnstyledButton>
      </Flex>
      {isOpen && (
        <div className={cx(CS.px3, CS.pb2, CS.pt1)}>
          {description && (
            <Markdown className={CS.mb1} c="text-secondary">
              {description}
            </Markdown>
          )}
          <pre
            className={cx(
              CS.bgLight,
              CS.bordered,
              CS.rounded,
              CS.p1,
              CS.textMonospace,
              CS.textSmall,
              CS.textPreWrap,
              CS.overflowAuto,
            )}
            style={{ maxHeight: 320 }}
          >
            {content}
          </pre>
          {canWrite && (
            <Button
              className={SnippetRowS.SnippetButton}
              variant="subtle"
              leftSection={
                <Icon name={snippet.archived ? "unarchive" : "pencil"} />
              }
              onClick={
                snippet.archived
                  ? () => updateSnippet({ id: snippet.id, archived: false })
                  : () => setModalSnippet?.(snippet)
              }
            >
              {snippet.archived ? t`Unarchive` : t`Edit`}
            </Button>
          )}
        </div>
      )}
    </div>
  );
}
