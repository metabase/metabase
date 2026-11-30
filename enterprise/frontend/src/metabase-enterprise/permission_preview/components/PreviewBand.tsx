import { jt, t } from "ttag";

import { Badge, Button, Flex, Icon, Text, Tooltip } from "metabase/ui";
import type { User } from "metabase-types/api";

import { AddressBox } from "./AddressBox";
import S from "./PreviewBand.module.css";

interface PreviewBandProps {
  user: User;
  isStarted: boolean;
  linkText: string;
  frameKey: string | null;
  onOpen: (item: string, linkText: string) => void;
  onGoHome: () => void;
}

/** Says whose view the frame shows and that it is read-only, above the address box. */
export function PreviewBand({
  user,
  isStarted,
  linkText,
  frameKey,
  onOpen,
  onGoHome,
}: PreviewBandProps) {
  return (
    <div className={S.band} role="status" aria-label={t`Previewing as`}>
      <div className={S.who}>
        <Flex align="center" gap="sm">
          <Icon name="eye" c="text-primary" />
          <Text fw="bold" c="text-primary">
            {isStarted
              ? jt`Previewing as ${<strong key="name">{user.common_name}</strong>}`
              : t`Starting the preview…`}
          </Text>
        </Flex>
        <Tooltip
          label={t`Nothing you change here is saved. Previews are recorded in the audit log.`}
        >
          <Badge variant="outline" color="neutral">{t`Read-only`}</Badge>
        </Tooltip>
      </div>
      <div className={S.controls}>
        <Tooltip label={t`Back to all collections`}>
          <Button
            className={S.bandButton}
            aria-label={t`Back to all collections`}
            leftSection={<Icon name="home" />}
            onClick={onGoHome}
          />
        </Tooltip>
        <AddressBox linkText={linkText} frameKey={frameKey} onOpen={onOpen} />
      </div>
    </div>
  );
}
