import { t } from "ttag";

import { ActionIcon, Icon } from "metabase/ui";

import S from "./PanelHeader.module.css";

type PanelHeaderProps = {
  title: string;
  onBack?: () => void;
  onClose: () => void;
};

export function PanelHeader({ title, onBack, onClose }: PanelHeaderProps) {
  return (
    <div className={S.header}>
      <div className={S.start}>
        {onBack != null && (
          <ActionIcon
            variant="default"
            size="sm"
            aria-label={t`Back to the list of expressions`}
            onClick={onBack}
          >
            <Icon name="arrow_left" size={12} />
          </ActionIcon>
        )}
        <h4 className={S.title}>{title}</h4>
      </div>
      <ActionIcon
        variant="subtle"
        color="neutral"
        size="sm"
        aria-label={t`Close the list of expressions`}
        onClick={onClose}
      >
        <Icon name="close" size={12} />
      </ActionIcon>
    </div>
  );
}
