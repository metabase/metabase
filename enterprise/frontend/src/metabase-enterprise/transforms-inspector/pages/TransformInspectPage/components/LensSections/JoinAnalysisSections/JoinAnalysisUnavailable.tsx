import { t } from "ttag";

import { Alert, Icon, List, Stack, Text } from "metabase/ui";
import type { InspectorLensUnavailable } from "metabase-types/api";

import { JoinNameCell } from "./components/JoinNameCell";

type JoinAnalysisUnavailableProps = {
  unavailable: InspectorLensUnavailable;
};

export const JoinAnalysisUnavailable = ({
  unavailable: { message, joins },
}: JoinAnalysisUnavailableProps) => (
  <Stack gap="lg">
    <Alert
      color="core-brand"
      icon={<Icon name="info" />}
      title={t`Join analysis isn't available for this query`}
    >
      {message}
    </Alert>
    {joins.length > 0 && (
      <Stack gap="sm">
        <Text fw={700}>{t`Joins in this query`}</Text>
        <List listStyleType="none" p={0} aria-label={t`Joins in this query`}>
          {joins.map(({ alias, strategy }, index) => (
            <List.Item key={index}>
              <JoinNameCell
                joinAlias={alias || t`Unknown`}
                joinStrategy={strategy}
              />
            </List.Item>
          ))}
        </List>
      </Stack>
    )}
  </Stack>
);
