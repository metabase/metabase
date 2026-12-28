import cx from "classnames";
import { t } from "ttag";

import { ForwardRefLink } from "metabase/common/components/Link";
import CS from "metabase/css/core/index.css";
import { ActionIcon, Anchor, FixedSizeIcon, Group, Tooltip } from "metabase/ui";
import * as Urls from "metabase/urls";
import { TOOLTIP_OPEN_DELAY_MS } from "metabase/utils/constants";
import type { Card, WritebackAction } from "metabase-types/api";

import S from "./SidebarHeader.module.css";

type SidebarHeaderProps = {
  action: WritebackAction;
  card: Card;
  onClose: () => void;
};

export function SidebarHeader({ action, card, onClose }: SidebarHeaderProps) {
  const link = Urls.action(
    { id: card.id, name: card.name },
    { id: action.id, name: action.name },
  );

  return (
    <Group gap="0.75rem" wrap="nowrap" align="start" justify="space-between">
      <Anchor
        className={cx(CS.textWrap, S.link)}
        component={ForwardRefLink}
        fz="h3"
        fw="bold"
        lh="h3"
        to={link}
        target="_blank"
      >
        {action.name}
      </Anchor>
      <Group gap="xxs" wrap="nowrap">
        <Tooltip label={t`Open in new tab`} openDelay={TOOLTIP_OPEN_DELAY_MS}>
          <ActionIcon
            variant="subtle"
            component={ForwardRefLink}
            to={link}
            target="_blank"
            aria-label={t`Open in new tab`}
          >
            <FixedSizeIcon name="external" />
          </ActionIcon>
        </Tooltip>
        <ActionIcon variant="subtle" aria-label={t`Close`} onClick={onClose}>
          <FixedSizeIcon name="close" />
        </ActionIcon>
      </Group>
    </Group>
  );
}
