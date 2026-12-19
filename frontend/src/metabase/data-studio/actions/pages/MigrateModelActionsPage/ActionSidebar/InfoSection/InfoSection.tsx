import type { ReactNode } from "react";
import { t } from "ttag";

import { DateTime } from "metabase/common/components/DateTime";
import CS from "metabase/css/core/index.css";
import { Box, Group, Card as MantineCard, Stack } from "metabase/ui";
import type { WritebackAction } from "metabase-types/api";

import S from "./InfoSection.module.css";

type InfoSectionProps = {
  action: WritebackAction;
};

export function InfoSection({ action }: InfoSectionProps) {
  return (
    <MantineCard
      p={0}
      shadow="none"
      withBorder
      role="region"
      aria-label={t`Info`}
    >
      <InfoSectionItem label={t`Description`}>
        {action.description ? (
          <Box className={CS.textWrap}>{action.description}</Box>
        ) : (
          <Box c="text-secondary">{t`No description`}</Box>
        )}
      </InfoSectionItem>
      {action.creator != null && (
        <InfoSectionItem label={t`Created by`} date={action.created_at}>
          <Box className={CS.textWrap}>{action.creator.common_name}</Box>
        </InfoSectionItem>
      )}
    </MantineCard>
  );
}

type InfoSectionItemProps = {
  label: string;
  date?: string;
  children?: ReactNode;
};

function InfoSectionItem({ label, date, children }: InfoSectionItemProps) {
  return (
    <Stack className={S.section} p="lg" gap="xxs">
      <Box className={CS.textWrap} c="text-secondary" fz="sm" lh="h5">
        {label}
      </Box>
      <Group lh="h4" justify="space-between" wrap="nowrap">
        {children}
        {date != null && (
          <Box c="text-secondary">
            <DateTime className={CS.textNoWrap} value={date} unit="day" />
          </Box>
        )}
      </Group>
    </Stack>
  );
}
