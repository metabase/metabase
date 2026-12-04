import { t } from "ttag";

import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import {
  Icon,
  Modal,
  NavLink,
  ScrollArea,
  Stack,
  Tabs,
  Text,
} from "metabase/ui";
import { useListActionProvidersQuery } from "metabase-enterprise/api";
import type {
  ActionProvider,
  ActionProviderTemplate,
} from "metabase-types/api";

import { getProviderIconName } from "../../utils";

type TemplatePickerModalProps = {
  /** Called with the picked template's reference, `provider/template`. */
  onSelect: (templateRef: string) => void;
  onClose: () => void;
};

/** The built-in templates, by provider, to start a new HTTP action from. */
export function TemplatePickerModal({
  onSelect,
  onClose,
}: TemplatePickerModalProps) {
  const {
    data: providers = [],
    isLoading,
    error,
  } = useListActionProvidersQuery();

  return (
    <Modal
      title={t`New HTTP action from a template`}
      size="xl"
      opened
      onClose={onClose}
    >
      {isLoading || error !== undefined ? (
        <LoadingAndErrorWrapper loading={isLoading} error={error} />
      ) : (
        <Tabs
          defaultValue={providers[0]?.id}
          orientation="vertical"
          h="24rem"
          mt="sm"
        >
          <Tabs.List w="12rem" flex="none">
            {providers.map((provider) => (
              <Tabs.Tab
                key={provider.id}
                value={provider.id}
                leftSection={<Icon name={getProviderIconName(provider)} />}
              >
                {provider.name}
              </Tabs.Tab>
            ))}
          </Tabs.List>
          {providers.map((provider) => (
            <Tabs.Panel key={provider.id} value={provider.id} pl="lg">
              <ScrollArea h="100%">
                <Stack gap="xs">
                  {provider.templates.map((template) => (
                    <NavLink
                      key={template.id}
                      component="button"
                      label={<TemplatePickerItemLabel template={template} />}
                      rightSection={<Icon name="chevronright" />}
                      onClick={() =>
                        onSelect(getTemplateRef(provider, template))
                      }
                    />
                  ))}
                </Stack>
              </ScrollArea>
            </Tabs.Panel>
          ))}
        </Tabs>
      )}
    </Modal>
  );
}

function getTemplateRef(
  provider: ActionProvider,
  template: ActionProviderTemplate,
): string {
  return `${provider.id}/${template.id}`;
}

type TemplatePickerItemLabelProps = {
  template: ActionProviderTemplate;
};

function TemplatePickerItemLabel({ template }: TemplatePickerItemLabelProps) {
  return (
    <Stack gap="xs" py="xs">
      <Text fw="bold">{template.name}</Text>
      <Text size="sm" c="text-secondary">
        {template.description}
      </Text>
    </Stack>
  );
}
