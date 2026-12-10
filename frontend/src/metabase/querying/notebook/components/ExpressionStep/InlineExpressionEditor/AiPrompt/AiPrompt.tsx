import cx from "classnames";
import { type KeyboardEvent, type RefObject, useEffect } from "react";
import { jt, t } from "ttag";

import { Icon, Textarea, UnstyledButton } from "metabase/ui";

import S from "./AiPrompt.module.css";

type AiPromptProps = {
  inputRef: RefObject<HTMLTextAreaElement | null>;
  prompt: string;
  /** The current formula, which the prompt asks AI to change. */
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
    attachment != null
      ? jt`Ask AI, or type ${key} to edit the expression`
      : jt`Ask AI, or type ${key} to write an expression`;

  return (
    <div className={S.aiPrompt}>
      <div className={S.field}>
        <Textarea
          ref={inputRef}
          variant="unstyled"
          autosize
          minRows={1}
          value={prompt}
          readOnly={isGenerating}
          aria-label={t`Ask AI`}
          classNames={{
            root: S.root,
            wrapper: S.wrapper,
            input: cx(S.input, { [S.isGenerating]: isGenerating }),
          }}
          autoFocus
          onChange={(event) => onPromptChange(event.target.value)}
          onKeyDown={handleKeyDown}
        />
        {prompt === "" && (
          <div className={S.placeholder} aria-hidden>
            {placeholder}
          </div>
        )}
      </div>
      {attachment != null && (
        <div
          className={cx(S.attachment, { [S.isDisabled]: isGenerating })}
          data-testid="ai-prompt-attachment"
          onDoubleClick={isGenerating ? undefined : onEnterCode}
        >
          <span className={S.attachmentCode}>= {attachment}</span>
          <UnstyledButton
            className={S.removeButton}
            aria-label={t`Remove the expression`}
            disabled={isGenerating}
            onClick={onRemoveAttachment}
          >
            <Icon name="close" size={12} />
          </UnstyledButton>
        </div>
      )}
    </div>
  );
}
