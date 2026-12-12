import type { Ref } from "react";
import { t } from "ttag";

import { ActionIcon, Flex, Icon } from "metabase/ui";

import S from "./PanelHeader.module.css";

type PanelHeaderProps = {
  title: string;
  onBack?: () => void;
  backButtonRef?: Ref<HTMLButtonElement>;
  onClose: () => void;
};

export function PanelHeader({
  title,
  onBack,
  backButtonRef,
  onClose,
}: PanelHeaderProps) {
  return (
    <Flex align="center" justify="space-between" p="xl">
      <Flex align="center" gap="lg" miw={0}>
        {onBack !== undefined && (
          <ActionIcon
            variant="default"
            size="sm"
            ref={backButtonRef}
            aria-label={t`Back to the list of expressions`}
            onClick={onBack}
          >
            <Icon name="arrow_left" size={12} />
          </ActionIcon>
        )}
        <h4 className={S.title}>{title}</h4>
      </Flex>
      <ActionIcon
        variant="subtle"
        color="neutral"
        size="sm"
        aria-label={t`Close list of expressions`}
        onClick={onClose}
      >
        <Icon name="close" size={12} />
      </ActionIcon>
    </Flex>
  );
}
