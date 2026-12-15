import cx from "classnames";
import { type KeyboardEvent, type RefObject, useEffect } from "react";
import { jt, t } from "ttag";

import visuallyHidden from "metabase/css/core/visually-hidden.module.css";
import { Box, Flex, Icon, Textarea, UnstyledButton } from "metabase/ui";

import S from "./AiPrompt.module.css";

type AiPromptProps = {
  inputRef: RefObject<HTMLTextAreaElement | null>;
  prompt: string;
  attachment: string | null;
  isGenerating: boolean;
  onPromptChange: (prompt: string) => void;
  onSubmit: () => void;
  onEnterCode: () => void;
  onRemoveAttachment: () => void;
};

export function AiPrompt({
  inputRef,
  prompt,
  attachment,
  isGenerating,
  onPromptChange,
  onSubmit,
  onEnterCode,
  onRemoveAttachment,
}: AiPromptProps) {
  // a prompt kept from the last answer opens with the cursor at its end
  useEffect(() => {
    const input = inputRef.current;
    input?.setSelectionRange(input.value.length, input.value.length);
  }, [inputRef]);

  const handleKeyDown = (event: KeyboardEvent<HTMLTextAreaElement>) => {
    const hasModifier = event.metaKey || event.ctrlKey || event.altKey;
    // only a typed "=", so that a pasted spreadsheet formula like "=IF(…)" goes to AI
    const isCodeKey = event.key === "=" && prompt === "" && !hasModifier;
    const isSubmitKey =
      event.key === "Enter" &&
      (event.metaKey || event.ctrlKey) &&
      !event.nativeEvent.isComposing;
    if (isCodeKey) {
      event.preventDefault();
      onEnterCode();
    } else if (isSubmitKey) {
      event.preventDefault();
      onSubmit();
    }
  };

  const key = (
    <kbd key="key" className={S.key}>
      =
    </kbd>
  );
  const placeholder =
    attachment !== null
      ? jt`Ask AI, or type ${key} to edit the expression`
      : jt`Ask AI, or type ${key} to write an expression`;

  return (
    <Flex
      className={S.aiPrompt}
      direction="column"
      flex={1}
      gap="1.375rem"
      miw={0}
      maw="50rem"
    >
      <Box pos="relative" miw={0}>
        <Textarea
          ref={inputRef}
          variant="unstyled"
          autosize
          minRows={1}
          value={prompt}
          readOnly={isGenerating}
          aria-label={t`Prompt for AI`}
          description={prompt === "" ? placeholder : undefined}
          aria-keyshortcuts="Control+Enter Meta+Enter"
          classNames={{
            root: S.root,
            wrapper: S.wrapper,
            description: visuallyHidden.visuallyHidden,
            input: cx(S.input, { [S.isGenerating]: isGenerating }),
          }}
          autoFocus
          onChange={(event) => onPromptChange(event.target.value)}
          onKeyDown={handleKeyDown}
        />
        {prompt === "" && (
          <Box
            className={S.placeholder}
            pos="absolute"
            inset={0}
            c="text-disabled"
            fz="md"
            lh="1.25rem"
            aria-hidden
          >
            {placeholder}
          </Box>
        )}
      </Box>
      {attachment !== null && (
        <Flex
          className={cx(S.attachment, { [S.isDisabled]: isGenerating })}
          align="center"
          gap="xxs"
          maw="20rem"
          h="1.5rem"
          px="sm"
          data-testid="ai-prompt-attachment"
          onDoubleClick={isGenerating ? undefined : onEnterCode}
        >
          <Box
            component="span"
            className={S.attachmentCode}
            flex={1}
            miw={0}
            fz="0.6875rem"
            fw={500}
            lh="0.75rem"
          >
            = {attachment}
          </Box>
          <UnstyledButton
            className={S.removeButton}
            aria-label={t`Remove the expression`}
            disabled={isGenerating}
            onClick={onRemoveAttachment}
          >
            <Icon name="close" size={12} />
          </UnstyledButton>
        </Flex>
      )}
    </Flex>
  );
}
