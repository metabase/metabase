import { useState } from "react";
import { t } from "ttag";

import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import {
  Badge,
  Card,
  Code,
  Flex,
  Group,
  Icon,
  Stack,
  Text,
  Title,
  UnstyledButton,
} from "metabase/ui";
import { titleize } from "metabase/utils/formatting/strings";
import type { HttpActionParameter } from "metabase-types/api";

import {
  type HttpActionErrors,
  type HttpActionParameterItem,
  getErrorMessages,
} from "../../hooks/use-http-action-draft";
import { HttpActionErrorList } from "../HttpActionErrorList";

import { HttpParameterDetails } from "./HttpParameterDetails";
import { getParameterTypeLabel } from "./utils";

const PARAMETERS_KEY = "http_action.parameters";

type HttpParametersEditorProps = {
  items: HttpActionParameterItem[];
  errors: HttpActionErrors;
  readOnly: boolean;
  /** Called with every parameter of the action, those its placeholders add included. */
  onChange: (parameters: HttpActionParameter[]) => void;
};

export function HttpParametersEditor({
  items,
  errors,
  readOnly,
  onChange,
}: HttpParametersEditorProps) {
  const [selectedSlug, setSelectedSlug] = useState<string>();
  const selectedIndex = items.findIndex(
    ({ parameter }) => parameter.slug === selectedSlug,
  );
  const selectedItem = items[selectedIndex];
  const parameters = items.map(({ parameter }) => parameter);

  const handleParameterChange = (index: number, next: HttpActionParameter) => {
    onChange(
      parameters.map((parameter, i) => (i === index ? next : parameter)),
    );
  };

  const handleParameterRemove = (index: number) => {
    onChange(parameters.filter((_parameter, i) => i !== index));
    setSelectedSlug(undefined);
  };

  return (
    <Flex gap="xl" align="flex-start" data-testid="http-parameters-editor">
      <Stack flex="1 1 0" gap="lg">
        <Stack gap="xs">
          <Title order={4}>{t`Parameters`}</Title>
          <Text c="text-secondary">
            {t`What the app passes to the action, one per {{params.name}} placeholder in the request. A placeholder that names no parameter adds one.`}
          </Text>
        </Stack>
        <HttpActionErrorList
          messages={getErrorMessages(errors, PARAMETERS_KEY, {
            withRows: false,
          })}
        />
        {items.length > 0 ? (
          <Stack component="ul" gap="sm" aria-label={t`Parameters`}>
            {items.map((item, index) => (
              <HttpParameterListItem
                key={item.parameter.slug}
                item={item}
                hasErrors={
                  getErrorMessages(errors, getParameterKey(index)).length > 0
                }
                isSelected={index === selectedIndex}
                onSelect={() => setSelectedSlug(item.parameter.slug)}
              />
            ))}
          </Stack>
        ) : (
          <Card p={0} shadow="none" withBorder>
            <ListEmptyState
              label={t`The request has no {{params.name}} placeholders.`}
            />
          </Card>
        )}
      </Stack>
      {selectedItem !== undefined && (
        <Stack flex="1 1 0">
          <HttpParameterDetails
            key={selectedItem.parameter.slug}
            item={selectedItem}
            errors={errors}
            errorKey={getParameterKey(selectedIndex)}
            readOnly={readOnly}
            onChange={(next) => handleParameterChange(selectedIndex, next)}
            onRemove={() => handleParameterRemove(selectedIndex)}
          />
        </Stack>
      )}
    </Flex>
  );
}

function getParameterKey(index: number) {
  return `${PARAMETERS_KEY}[${index}]`;
}

type HttpParameterListItemProps = {
  item: HttpActionParameterItem;
  hasErrors: boolean;
  isSelected: boolean;
  onSelect: () => void;
};

function HttpParameterListItem({
  item: { parameter, isUsed },
  hasErrors,
  isSelected,
  onSelect,
}: HttpParameterListItemProps) {
  return (
    <Card
      component="li"
      aria-label={parameter.slug}
      p={0}
      bg={
        isSelected
          ? "background_surface-brand-subtle"
          : "background_page-primary"
      }
      withBorder
    >
      <UnstyledButton w="100%" px="lg" py="md" onClick={onSelect}>
        <Stack gap="xs">
          <Group gap="sm" wrap="nowrap">
            <Text fw="bold" lineClamp={1}>
              {parameter.name || titleize(parameter.slug)}
            </Text>
            {hasErrors && (
              <Icon
                name="warning"
                c="feedback-negative"
                aria-label={t`Has errors`}
              />
            )}
          </Group>
          <Group gap="sm">
            <Code>{`{{params.${parameter.slug}}}`}</Code>
            <Badge variant="light" color="neutral">
              {parameter.required
                ? t`${getParameterTypeLabel(parameter.type)} · Required`
                : getParameterTypeLabel(parameter.type)}
            </Badge>
            {parameter.hidden && (
              <Badge variant="light" color="neutral">
                {t`Hidden`}
              </Badge>
            )}
            {!isUsed && (
              <Badge variant="light" color="warning">
                {t`Not used`}
              </Badge>
            )}
          </Group>
        </Stack>
      </UnstyledButton>
    </Card>
  );
}
