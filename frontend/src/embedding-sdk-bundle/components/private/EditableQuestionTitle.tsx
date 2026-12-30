import { createContext, useContext, useState } from "react";
import { t } from "ttag";

import { useSdkQuestionContext } from "embedding-sdk-bundle/components/private/SdkQuestion/context";
import { EditableText } from "metabase/common/components/EditableText";
import { QUESTION_NAME_MAX_LENGTH } from "metabase/common/utils/card";
import { useTranslateContent } from "metabase/content-translation/hooks";
import { Text } from "metabase/ui";

import S from "./EditableQuestionTitle.module.css";

/** `true` locks the title of every question below it */
export const QuestionTitleLockContext = createContext(false);

export const useCanRenameQuestion = () => {
  const { question, isSaveEnabled, isTitleEditable } = useSdkQuestionContext();
  const isTitleLocked = useContext(QuestionTitleLockContext);

  return Boolean(
    !isTitleLocked &&
    isTitleEditable &&
    isSaveEnabled &&
    question?.isSaved() &&
    question.canWrite() &&
    !question.isArchived(),
  );
};

/** Takes the typography of its parent element */
export const EditableQuestionTitle = () => {
  const { question, onRename } = useSdkQuestionContext();
  const [failureCount, setFailureCount] = useState(0);
  const [hasFailed, setHasFailed] = useState(false);
  const [isFocused, setIsFocused] = useState(false);
  const [pendingName, setPendingName] = useState<string | null>(null);
  const tc = useTranslateContent();
  const name = question?.displayName() ?? "";

  const handleChange = (nextName: string) => {
    if (nextName === name) {
      return;
    }

    setHasFailed(false);
    setPendingName(nextName);
    onRename(nextName)
      .catch(() => {
        // A new key makes the input show the old name again
        setFailureCount((count) => count + 1);
        setHasFailed(true);
      })
      .finally(() => setPendingName(null));
  };

  return (
    <>
      <EditableText
        key={`${name}-${failureCount}`}
        className={S.title}
        // At rest the title is translated, the edit field has the stored name
        initialValue={isFocused ? name : (pendingName ?? tc(name))}
        onFocus={() => setIsFocused(true)}
        onBlur={() => setIsFocused(false)}
        placeholder={t`Add title`}
        maxLength={QUESTION_NAME_MAX_LENGTH}
        onChange={handleChange}
        isDisabled={pendingName !== null}
        data-testid="sdk-question-title"
        c="inherit"
        lh="inherit"
        p={0}
        m={-1}
      />
      {/* The SDK shows no toasts */}
      {hasFailed && (
        <Text
          component="div"
          c="feedback-negative"
          fz="sm"
          fw={400}
          role="alert"
        >
          {t`Failed to rename the question`}
        </Text>
      )}
    </>
  );
};
