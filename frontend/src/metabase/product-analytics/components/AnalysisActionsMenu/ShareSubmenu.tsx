import { t } from "ttag";

import { getUserIsAdmin } from "metabase/current-user";
import {
  COPY_TIMEOUT_MS,
  LinkCopiedTooltipLabel,
} from "metabase/embedding/components/SharingMenu/LinkCopiedTooltipLabel";
import { CopyPublicLinkMenuItem } from "metabase/embedding/components/SharingMenu/MenuItems/CopyPublicLinkMenuItem";
import { InviteToViewMenuItem } from "metabase/embedding/components/SharingMenu/MenuItems/InviteToViewMenuItem";
import { PublicLinkMenuItem } from "metabase/embedding/components/SharingMenu/MenuItems/PublicLinkMenuItem";
import type { QuestionSharingModalType } from "metabase/embedding/components/SharingMenu/types";
import { GUEST_EMBED_EMBEDDING_TYPE } from "metabase/embedding/constants";
import { useSharingModal } from "metabase/embedding/hooks/use-sharing-modal";
import { useSelector } from "metabase/redux";
import { useSetting } from "metabase/settings";
import { CopyButton, Icon, Menu, Tooltip } from "metabase/ui";
import * as Urls from "metabase/urls";
import type { Card } from "metabase-types/api";

import type { AnalysisModalType } from "./types";

type ShareSubmenuProps = {
  card: Card;
  shareUrl: string;
  onOpenModal: (modal: AnalysisModalType) => void;
};

export const ShareSubmenu = ({
  card,
  shareUrl,
  onOpenModal,
}: ShareSubmenuProps) => {
  const isAdmin = useSelector(getUserIsAdmin);
  const isPublicSharingEnabled = useSetting("enable-public-sharing");
  const { setModalType: setSharingModalType } =
    useSharingModal<QuestionSharingModalType>({
      resource: card,
      resourceType: "question",
    });
  const publicUuid = card.public_uuid;
  const hasPublicLink = publicUuid != null;

  return (
    <Menu.Sub position="left-start">
      <Menu.Sub.Target>
        <Menu.Sub.Item leftSection={<Icon name="share" />}>
          {t`Share`}
        </Menu.Sub.Item>
      </Menu.Sub.Target>
      <Menu.Sub.Dropdown>
        <CopyButton value={shareUrl} timeout={COPY_TIMEOUT_MS}>
          {({ copied, copy }) => (
            <Tooltip label={<LinkCopiedTooltipLabel />} opened={copied}>
              <Menu.Item
                leftSection={<Icon name="link" />}
                closeMenuOnClick={false}
                onClick={copy}
              >
                {t`Copy link`}
              </Menu.Item>
            </Tooltip>
          )}
        </CopyButton>
        {isAdmin && (
          <>
            <Menu.Item
              leftSection={<Icon name="embed" />}
              onClick={() => setSharingModalType(GUEST_EMBED_EMBEDDING_TYPE)}
            >
              {t`Embed`}
            </Menu.Item>
            <InviteToViewMenuItem onClick={() => onOpenModal("invite")} />
            {isPublicSharingEnabled && (hasPublicLink || card.can_write) && (
              <PublicLinkMenuItem
                hasPublicLink={hasPublicLink}
                entity={{ model: "card", id: card.id }}
                onClick={() => onOpenModal("public-link")}
              />
            )}
          </>
        )}
        {!isAdmin && publicUuid != null && (
          <CopyPublicLinkMenuItem
            url={Urls.publicQuestion({ uuid: publicUuid })}
          />
        )}
      </Menu.Sub.Dropdown>
    </Menu.Sub>
  );
};
