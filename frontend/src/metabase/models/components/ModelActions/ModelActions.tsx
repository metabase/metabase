import { jt, t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { Group, Icon, Paper, Stack, Title } from "metabase/ui";
import * as Urls from "metabase/urls";
import type Question from "metabase-lib/v1/Question";

import { ModelActionDetails } from "./ModelActionDetails";
import { ModelActionsAlert } from "./ModelActionsAlert";

interface Props {
  model: Question;
  shouldShowActionsUI: boolean;
}

function ModelActions({ model, shouldShowActionsUI }: Props) {
  return (
    <Stack p="3rem 4rem" mih="90dvh" gap="xl">
      <Title order={2}>
        <Group gap="sm">
          {jt`Actions for ${(
            <Group key="group" gap="xxs">
              <Icon name="model" size={24} />
              <Link
                variant="brand"
                to={Urls.model({
                  id: model.id(),
                  name: model.displayName() ?? undefined,
                })}
              >
                {model.displayName()}
              </Link>
            </Group>
          )}`}
        </Group>
      </Title>
      <ModelActionsAlert />
      <Paper p="xl">
        {shouldShowActionsUI ? (
          <ModelActionDetails model={model} />
        ) : (
          <>{t`Actions are not enabled for this model.`}</>
        )}
      </Paper>
    </Stack>
  );
}

// eslint-disable-next-line import/no-default-export -- deprecated usage
export default ModelActions;
