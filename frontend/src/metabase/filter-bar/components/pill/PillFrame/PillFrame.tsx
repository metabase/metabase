import type { ReactNode } from "react";
import { t } from "ttag";

import { ActionIcon, Flex, Icon } from "metabase/ui";

import S from "./PillFrame.module.css";

type PillFrameProps = {
  isSelected?: boolean;
  isEditing?: boolean;
  /** Display as text (as if there was no frame) */
  isText?: boolean;
  hasError?: boolean;
  isOpaqueContent?: boolean;
  children: ReactNode;
  onRemove?: () => void;
};

export const PillFrame = ({
  isSelected = false,
  isEditing = false,
  isText = false,
  hasError = false,
  isOpaqueContent = false,
  children,
  onRemove,
}: PillFrameProps) => (
  <Flex
    className={S.frame}
    component="span"
    align="center"
    data-opaque-content={isOpaqueContent || undefined}
    data-testid={isEditing ? undefined : "filter-pill"}
    data-selected={isSelected || undefined}
    data-editing={isEditing || undefined}
    data-text={isText || undefined}
    data-error={hasError || undefined}
  >
    {children}
    {!isText && onRemove !== undefined && (
      <ActionIcon
        className={S.remove}
        size="xs"
        variant="subtle"
        aria-label={t`Remove filter`}
        contentEditable={false}
        onMouseDown={(event) => event.preventDefault()}
        onClick={(event) => {
          event.stopPropagation();
          onRemove();
        }}
      >
        <Icon name="close" />
      </ActionIcon>
    )}
  </Flex>
);
