import { t } from "ttag";

import { Loader, Text, Tooltip } from "metabase/ui";

type JoinStepStatCellProps = {
  value: undefined | unknown;
  isLoading: boolean;
  hasFailed?: boolean;
};

export const JoinStepStatCell = ({
  value,
  isLoading,
  hasFailed = false,
}: JoinStepStatCellProps) => {
  if (isLoading) {
    return <Loader size="xs" />;
  }
  if (hasFailed) {
    return (
      <Tooltip label={t`This count couldn't be calculated`}>
        <Text c="text-secondary">{t`Failed`}</Text>
      </Tooltip>
    );
  }
  return <Text fw={500}>{value?.toString() ?? "-"}</Text>;
};
