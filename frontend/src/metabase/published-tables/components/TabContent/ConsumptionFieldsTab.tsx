import cx from "classnames";
import { type ReactNode, useState } from "react";
import { t } from "ttag";

import { useGetFieldValuesQuery } from "metabase/api/field";
import { Link } from "metabase/common/components/Link";
import { getColumnIcon } from "metabase/common/utils/columns";
import {
  getSemanticTypeIcon,
  getSemanticTypeName,
} from "metabase/common/utils/fields";
import { useParams } from "metabase/router";
import {
  ActionIcon,
  Box,
  Center,
  Flex,
  Group,
  Icon,
  Pill,
  Skeleton,
  Stack,
  Text,
  TextInput,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import * as Lib from "metabase-lib";
import type { Field, FieldId, Table } from "metabase-types/api";

import { usePublishedTableLocation } from "../../hooks/use-published-table-location";
import CardS from "../../variants/ListVariant/ListVariant.module.css";

import S from "./ConsumptionFieldsTab.module.css";

/** Values past this many are counted, not listed. */
const MAX_VALUES = 100;

interface ConsumptionFieldsTabProps {
  table: Table;
}

/**
 * The Fields tab for someone reading the table: find a field, and see what it
 * means and what it holds. Nothing here can be edited.
 */
export function ConsumptionFieldsTab({ table }: ConsumptionFieldsTabProps) {
  const params = useParams<{ fieldId?: string }>();
  const { basePath, search } = usePublishedTableLocation();
  const [searchText, setSearchText] = useState("");

  const fields = table.fields ?? [];
  const fieldId = Urls.extractEntityId(params.fieldId);
  const field = fields.find((field) => field.id === fieldId);

  const term = searchText.trim().toLowerCase();
  const matchingFields = fields.filter((field) =>
    [field.display_name, field.name, field.description].some((text) =>
      text?.toLowerCase().includes(term),
    ),
  );

  return (
    <Box
      className={CardS.card}
      flex={1}
      miw={0}
      data-testid="consumption-fields-card"
    >
      <Box p="lg">
        <TextInput
          value={searchText}
          onChange={(event) => setSearchText(event.target.value)}
          placeholder={t`Search the fields of ${table.display_name}`}
          aria-label={t`Search fields`}
          size="md"
          leftSection={<Icon name="search" />}
          rightSection={
            searchText.length > 0 ? (
              <ActionIcon
                aria-label={t`Clear search`}
                onClick={() => setSearchText("")}
              >
                <Icon name="close" />
              </ActionIcon>
            ) : null
          }
        />
      </Box>

      <Flex className={S.body} flex={1} mih={0}>
        <Stack className={S.fieldList} flex="0 0 24rem" gap={0}>
          {matchingFields.map((field) => (
            <Link
              key={String(field.id)}
              to={`${basePath}/fields/${field.id}${search}`}
              className={cx(S.field, { [S.selected]: field.id === fieldId })}
              aria-current={field.id === fieldId ? "true" : undefined}
            >
              <Center className={S.fieldIcon} w={32} h={32}>
                <Icon name={getFieldIcon(field)} c="text-secondary" />
              </Center>
              <Stack gap={2} miw={0}>
                <Text fw="bold" truncate>
                  {field.display_name}
                </Text>
                {field.description && (
                  <Text fz="sm" c="text-secondary" truncate>
                    {field.description}
                  </Text>
                )}
              </Stack>
            </Link>
          ))}
          {matchingFields.length === 0 && (
            <Hint
              title={t`No fields match your search`}
              message={t`The search looks at field names and descriptions.`}
            />
          )}
        </Stack>

        <Box className={S.detail} flex={1} miw={0}>
          {field != null && fieldId != null ? (
            <FieldOverview key={fieldId} field={field} fieldId={fieldId} />
          ) : (
            <Hint
              title={t`Pick a field`}
              message={t`See what it means and the values it holds.`}
            />
          )}
        </Box>
      </Flex>
    </Box>
  );
}

function getFieldIcon(field: Field) {
  return getColumnIcon(Lib.legacyColumnTypeInfo(field));
}

/** "type/BigInteger" reads as "Big Integer". */
function getDataTypeName(field: Field) {
  return (field.effective_type ?? field.base_type)
    .replace(/^type\//, "")
    .replace(/([a-z])([A-Z])/g, "$1 $2");
}

function FieldOverview({ field, fieldId }: { field: Field; fieldId: FieldId }) {
  const semanticTypeName = getSemanticTypeName(field.semantic_type);
  const fieldIcon = getFieldIcon(field);

  return (
    <Stack gap="xl" p="xl" maw="44rem" data-testid="field-overview">
      <Group gap="lg" wrap="nowrap">
        <Center className={S.detailIcon} w={56} h={56}>
          <Icon name={fieldIcon} size={24} />
        </Center>
        <Stack gap={2} miw={0}>
          <Text fz="1.5rem" lh="2rem" fw="bold" truncate>
            {field.display_name}
          </Text>
          <Text ff="monospace" fz="sm" c="text-secondary" truncate>
            {field.name}
          </Text>
        </Stack>
      </Group>

      <Section title={t`Description`}>
        <Text
          fz="lg"
          lh="1.6"
          c={field.description ? undefined : "text-secondary"}
        >
          {field.description || t`No description`}
        </Text>
      </Section>

      <Section title={t`Type`}>
        <Group gap="sm">
          {semanticTypeName != null && (
            <Pill size="md">
              <Flex align="center" gap="xs">
                <Icon
                  name={
                    getSemanticTypeIcon(field.semantic_type, fieldIcon) ??
                    fieldIcon
                  }
                  c="icon-secondary"
                />
                {semanticTypeName}
              </Flex>
            </Pill>
          )}
          <Pill size="md">{getDataTypeName(field)}</Pill>
        </Group>
      </Section>

      <Section title={t`Values`}>
        <FieldValues fieldId={fieldId} />
      </Section>
    </Stack>
  );
}

function FieldValues({ fieldId }: { fieldId: FieldId }) {
  const { data, isLoading } = useGetFieldValuesQuery(fieldId);
  const values = data?.values ?? [];

  if (isLoading) {
    return (
      <Stack gap="xs" aria-busy>
        {[70, 45, 60, 35].map((width) => (
          <Box key={width} className={S.value}>
            <Skeleton h={12} w={`${width}%`} radius="sm" />
          </Box>
        ))}
      </Stack>
    );
  }

  if (values.length === 0) {
    return (
      <Text c="text-secondary">
        {t`This field has no list of values. It may hold too many different ones to list.`}
      </Text>
    );
  }

  const hiddenCount = values.length - MAX_VALUES;

  return (
    <Stack gap="xs" data-testid="field-values">
      {values.slice(0, MAX_VALUES).map(([value, label], index) => (
        <Flex
          key={index}
          className={S.value}
          justify="space-between"
          align="center"
          gap="md"
        >
          <Text fw={500} truncate>
            {label ?? (value == null ? t`Empty` : String(value))}
          </Text>
          {label != null && (
            <Text ff="monospace" fz="sm" c="text-secondary">
              {String(value)}
            </Text>
          )}
        </Flex>
      ))}
      {(hiddenCount > 0 || data?.has_more_values) && (
        <Text fz="sm" c="text-secondary">
          {t`There are more values than the ones listed here.`}
        </Text>
      )}
    </Stack>
  );
}

function Section({ title, children }: { title: string; children: ReactNode }) {
  return (
    <Stack gap="sm">
      <Text fz="sm" fw="bold" c="text-secondary">
        {title}
      </Text>
      {children}
    </Stack>
  );
}

function Hint({ title, message }: { title: string; message: string }) {
  return (
    <Center h="100%" p="xl">
      <Stack gap="xs" align="center" maw={320} ta="center">
        <Text fw="bold">{title}</Text>
        <Text c="text-secondary">{message}</Text>
      </Stack>
    </Center>
  );
}
