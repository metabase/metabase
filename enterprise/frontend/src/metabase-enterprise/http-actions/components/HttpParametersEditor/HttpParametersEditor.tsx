import { useFormikContext } from "formik";
import { useMemo, useState } from "react";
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
  type HttpRequestFormValues,
  type ParameterItem,
  getParameterItems,
} from "../../hooks/use-http-request-form";
import { ErrorList, getErrorMessages, useFormErrors } from "../HttpActionForm";
import type { HttpActionParameterFields } from "../HttpParameterInputs";

import { HttpParameterDetails } from "./HttpParameterDetails";
import { getParameterTypeLabel, updateHttpActionParameter } from "./utils";

const PARAMETERS_KEY = "http_action.parameters";

/**
 * The parameters of the `http_action` of the form it's in, those its placeholders add included. Changing one writes
 * them all to the values, so an added one stays as it's changed.
 */
export function HttpParametersEditor() {
  const { values, setFieldValue } = useFormikContext<HttpRequestFormValues>();
  const errors = useFormErrors();
  const items = useMemo(() => getParameterItems(values), [values]);
  const [selectedSlug, setSelectedSlug] = useState<string>();
  const selectedIndex = items.findIndex(
    ({ parameter }) => parameter.slug === selectedSlug,
  );
  const selectedItem = items[selectedIndex];
  const setParameters = (
    update: (parameters: HttpActionParameter[]) => HttpActionParameter[],
  ) =>
    setFieldValue(
      PARAMETERS_KEY,
      update(items.map(({ parameter }) => parameter)),
    );

  const handleChange = (
    index: number,
    changes: Partial<HttpActionParameterFields>,
  ) =>
    setParameters((parameters) =>
      parameters.map((parameter, i) =>
        i === index ? updateHttpActionParameter(parameter, changes) : parameter,
      ),
    );

  const handleRemove = (index: number) => {
    setParameters((parameters) => parameters.filter((_p, i) => i !== index));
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
        <ErrorList prefix={PARAMETERS_KEY} withRows={false} />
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
            errorKey={getParameterKey(selectedIndex)}
            onChange={(changes) => handleChange(selectedIndex, changes)}
            onRemove={() => handleRemove(selectedIndex)}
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
  item: ParameterItem;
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
