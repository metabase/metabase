import { match } from "ts-pattern";
import { t } from "ttag";

import { Alert, Button, Icon, Stack, Text } from "metabase/ui";
import type { SandboxConversionFailure } from "metabase-types/api";

type FailedConversionAlertProps = {
  failure: SandboxConversionFailure | undefined;
  groupName: string;
  tableName: string;
  hasRemappings: boolean;
  onRepair: () => void;
};

const getFailureCopy = (failure: SandboxConversionFailure) =>
  match(failure)
    .with({ status: "closes" }, ({ source_question }) => ({
      reason: t`Whatever stopped the conversion has since been fixed: the question this sandbox used, “${source_question.name}”, would work as it is now.`,
      remedy: t`Open the old query, check it, and save.`,
      repairLabel: t`Review the old query`,
    }))
    .with({ status: "refused" }, ({ source_question, message }) => ({
      reason: t`The question this sandbox used, “${source_question.name}”, can’t be used as a sandbox query. Error details: “${message}”`,
      remedy: t`Change the query, or write a new one.`,
      repairLabel: t`Fix the old query`,
    }))
    .with({ status: "deleted" }, () => ({
      reason: t`The question this sandbox used has since been deleted.`,
      remedy: t`Write a new query.`,
      repairLabel: null,
    }))
    .exhaustive();

export const FailedConversionAlert = ({
  failure,
  groupName,
  tableName,
  hasRemappings,
  onRepair,
}: FailedConversionAlertProps) => {
  const copy = failure != null ? getFailureCopy(failure) : null;

  return (
    <Alert
      color="error"
      icon={<Icon name="warning" />}
      title={t`${groupName} can’t see ${tableName}`}
    >
      <Stack gap="sm" align="flex-start">
        <Text>{t`Sandboxes now hold their own queries, rather than using a card's query. An error occurred during query conversion for this sandbox.`}</Text>
        <Text>{t`Members of ${groupName} are blocked from ${tableName} until you give this sandbox a query again.`}</Text>
        {copy != null && (
          <>
            <Text>{copy.reason}</Text>
            <Text fw="bold">{copy.remedy}</Text>
            {hasRemappings && (
              <Text>
                {copy.repairLabel != null
                  ? t`Opening the old query keeps this sandbox’s attribute remappings. A new query starts without them.`
                  : t`A new query starts without this sandbox’s attribute remappings.`}
              </Text>
            )}
            {copy.repairLabel != null && (
              <Button size="compact-sm" onClick={onRepair}>
                {copy.repairLabel}
              </Button>
            )}
          </>
        )}
      </Stack>
    </Alert>
  );
};
