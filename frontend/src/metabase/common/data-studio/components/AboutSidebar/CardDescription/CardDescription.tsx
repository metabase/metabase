import { t } from "ttag";

import { useUpdateCardMutation } from "metabase/api";
import { EditableText } from "metabase/common/components/EditableText";
import { Markdown } from "metabase/common/components/Markdown";
import { useMetadataToasts } from "metabase/common/hooks";
import { Box } from "metabase/ui";
import type { Card, CardType } from "metabase-types/api";

interface CardDescriptionProps {
  card: Card;
}

export function CardDescription({ card }: CardDescriptionProps) {
  const [updateCard] = useUpdateCardMutation();
  const { sendSuccessToast, sendErrorToast } = useMetadataToasts();

  const handleChange = async (newValue: string) => {
    const newDescription = newValue.trim();
    const { error } = await updateCard({
      id: card.id,
      description: newDescription.length > 0 ? newDescription : null,
    });
    if (error) {
      sendErrorToast(getErrorMessage(card.type));
    } else {
      sendSuccessToast(getSuccessMessage(card.type));
    }
  };

  return (
    <Box mt="lg" data-testid="about-description">
      {card.can_write ? (
        <EditableText
          initialValue={card.description ?? ""}
          placeholder={t`No description`}
          isMarkdown
          isOptional
          isMultiline
          onChange={handleChange}
          px={0}
        />
      ) : (
        <Markdown>{card.description || t`No description`}</Markdown>
      )}
    </Box>
  );
}

function getSuccessMessage(cardType: CardType) {
  switch (cardType) {
    case "question":
      return t`Question description updated`;
    case "model":
      return t`Model description updated`;
    case "metric":
      return t`Metric description updated`;
    case "product-analysis":
      return t`Product analysis description updated`;
  }
}

function getErrorMessage(cardType: CardType) {
  switch (cardType) {
    case "question":
      return t`Failed to update question description`;
    case "model":
      return t`Failed to update model description`;
    case "metric":
      return t`Failed to update metric description`;
    case "product-analysis":
      return t`Failed to update product analysis description`;
  }
}
