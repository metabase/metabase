import { t } from "ttag";

import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { Card, Group, Icon, Stack, Text } from "metabase/ui";
import type {
  ActionProvider,
  ActionProviderTemplate,
} from "metabase-types/api";

import { getProviderIconName } from "../../utils";
import { HttpActionErrorList } from "../HttpActionErrorList";

type TemplateCardProps = {
  provider: ActionProvider;
  template: ActionProviderTemplate;
  errorMessages: string[];
};

export function TemplateCard({
  provider,
  template,
  errorMessages,
}: TemplateCardProps) {
  return (
    <TitleSection
      label={t`Template`}
      withCard={false}
      asRegion
      description={t`A template that this instance ships defines the request, the parameters and the response.`}
    >
      <Card withBorder>
        <Group gap="md" wrap="nowrap" align="flex-start">
          <Icon name={getProviderIconName(provider)} size={24} />
          <Stack gap="xs">
            <Text c="text-secondary">{provider.name}</Text>
            <Text fw="bold">{template.name}</Text>
            <Text>{template.description}</Text>
          </Stack>
        </Group>
      </Card>
      <HttpActionErrorList messages={errorMessages} />
    </TitleSection>
  );
}
