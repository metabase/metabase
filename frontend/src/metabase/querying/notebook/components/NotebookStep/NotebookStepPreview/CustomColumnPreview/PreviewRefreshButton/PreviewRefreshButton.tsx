import cx from "classnames";
import { t } from "ttag";

import { ActionIcon, Icon, Tooltip } from "metabase/ui";

import S from "./PreviewRefreshButton.module.css";

type PreviewRefreshButtonProps = {
  className?: string;
  isLoading?: boolean;
  onClick?: () => void;
};

export function PreviewRefreshButton({
  className,
  isLoading = false,
  onClick,
}: PreviewRefreshButtonProps) {
  return (
    <Tooltip label={t`Refresh`} disabled={isLoading}>
      <ActionIcon
        className={cx(S.root, className)}
        variant="filled"
        color="brand"
        size="lg"
        radius="xl"
        loading={isLoading}
        aria-label={t`Refresh`}
        onClick={onClick}
      >
        <Icon name="play_outlined" className={S.icon} />
      </ActionIcon>
    </Tooltip>
  );
}
