import { useMemo } from "react";

import Question from "metabase-lib/v1/Question";

import { NativeQueryModal, type QueryEditorVariant } from "./NativeQueryModal";

interface CreateQuestionModalProps {
  onSave: (id: number, name: string) => void;
  onClose: () => void;
  variant?: QueryEditorVariant;
}

export const CreateNativeQuestionModal = ({
  onSave,
  onClose,
  variant = "modal",
}: CreateQuestionModalProps) => {
  const question = useMemo(
    () =>
      Question.create({
        DEPRECATED_RAW_MBQL_type: "native",
      }),
    [],
  );

  const handleSaveNativeQuestion = async ({ card_id }: { card_id: number }) => {
    onSave(card_id, "New SQL query");
    if (variant === "modal") {
      onClose();
    }
  };

  return (
    <NativeQueryModal
      isOpen
      card={question.card()}
      variant={variant}
      onSave={handleSaveNativeQuestion}
      onClose={onClose}
    />
  );
};
