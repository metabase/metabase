import { jt, t } from "ttag";

import { Badge, Flex, Icon, Text, Tooltip } from "metabase/ui";
import type { User } from "metabase-types/api";

import { AddressBox } from "./AddressBox";
import S from "./PreviewBand.module.css";
import { PreviewedUserName } from "./PreviewedUserName";

interface PreviewBandProps {
  user: User;
  isStarted: boolean;
  linkText: string;
  frameKey: string | null;
  onOpenQuestion: (item: string) => void;
}

/** Says whose view the frame shows and that it is read-only, above the address box. */
export function PreviewBand({
  user,
  isStarted,
  linkText,
  frameKey,
  onOpenQuestion,
}: PreviewBandProps) {
  return (
    <div className={S.band} role="status" aria-label={t`Previewing as`}>
      <div className={S.who}>
        <Flex align="center" gap="sm">
          <Icon name="eye" c="text-primary" />
          <Text fw="bold" c="text-primary">
            {isStarted
              ? jt`Previewing as ${<PreviewedUserName key="name" user={user} />}`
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
        <AddressBox
          linkText={linkText}
          frameKey={frameKey}
          onOpen={onOpenQuestion}
        />
      </div>
    </div>
  );
}
