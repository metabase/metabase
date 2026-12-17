import { Fragment } from "react";
import { t } from "ttag";

import { useUpdateTableMutation } from "metabase/api";
import { useMetadataToasts } from "metabase/common/hooks";
import {
  AnalysisKindMenuItem,
  EVENT_TABLE_ENTITY_TYPE,
  type EditableRoleKey,
  OPTIONAL_ROLE_KEYS,
  PeopleTablePrompt,
  REQUIRED_ROLE_KEYS,
  canDatabaseRunAnalysisKind,
  canDatabaseRunAnyAnalysisKind,
  getAnalysisKinds,
  getColumnRoleLabel,
  getColumnRoleValue,
  getUnsupportedDatabaseMessage,
  isEventTable,
  isEventTableSetUp,
} from "metabase/product-analytics-core";
import { Button, Group, Icon, Menu, Stack, Text } from "metabase/ui";
import * as Urls from "metabase/urls";
import type {
  EventTableSettingKey,
  EventTableSettings,
  Table,
} from "metabase-types/api";

import { TableSectionGroup } from "../TableSectionGroup";

import { ColumnRoleInput } from "./ColumnRoleInput";
import S from "./EventSettings.module.css";

type EventSettingsProps = {
  table: Table;
};

export function EventSettings({ table }: EventSettingsProps) {
  const [updateTable] = useUpdateTableMutation();
  const { sendErrorToast, sendSuccessToast, sendUndoToast } =
    useMetadataToasts();
  const readOnly = !table.can_write;
  const isEvent = isEventTable(table);
  const isSetUp = isEventTableSetUp(table);

  const updateEventSettings = async (eventSettings: EventTableSettings) => {
    const previousEventSettings = table.event_settings ?? {};
    const { error } = await updateTable({
      id: table.id,
      event_settings: eventSettings,
    });
    if (error) {
      sendErrorToast(t`Failed to update event settings`);
    } else {
      sendSuccessToast(t`Event settings updated`, async () => {
        const { error } = await updateTable({
          id: table.id,
          event_settings: previousEventSettings,
        });
        sendUndoToast(error);
      });
    }
  };

  // The API replaces every role, so keep the ones that aren't changing. An
  // explicit `null` says no column plays the role.
  const handleColumnRoleChange = (
    roleKey: EventTableSettingKey,
    columnName: string | null,
  ) =>
    updateEventSettings({
      ...table.event_settings,
      [roleKey]: columnName,
    });

  const handleSetEventEntityType = async () => {
    const { error } = await updateTable({
      id: table.id,
      entity_type: EVENT_TABLE_ENTITY_TYPE,
    });
    if (error) {
      sendErrorToast(t`Failed to update entity type`);
    } else {
      sendSuccessToast(t`Entity type updated`, async () => {
        const { error } = await updateTable({
          id: table.id,
          entity_type: table.entity_type,
        });
        sendUndoToast(error);
      });
    }
  };

  const isSupported =
    table.db === undefined || canDatabaseRunAnyAnalysisKind(table.db);
  const disabled = readOnly || !isEvent || !isSupported;

  return (
    <Stack gap="lg" data-testid="table-event-settings">
      {isSupported ? (
        <SetUpNotice
          table={table}
          readOnly={readOnly}
          isEvent={isEvent}
          isSetUp={isSetUp}
          onSetEventEntityType={handleSetEventEntityType}
        />
      ) : (
        <Text c="text-secondary">
          {t`This table's database doesn't support product analysis.`}
        </Text>
      )}
      <ColumnRoleSection
        title={t`Required`}
        table={table}
        roleKeys={REQUIRED_ROLE_KEYS}
        isRequired
        disabled={disabled}
        onChange={handleColumnRoleChange}
      />
      <ColumnRoleSection
        title={t`Optional`}
        table={table}
        roleKeys={OPTIONAL_ROLE_KEYS}
        isRequired={false}
        disabled={disabled}
        onChange={handleColumnRoleChange}
      />
    </Stack>
  );
}

type SetUpNoticeProps = {
  table: Table;
  readOnly: boolean;
  isEvent: boolean;
  isSetUp: boolean;
  onSetEventEntityType: () => void;
};

function SetUpNotice({
  table,
  readOnly,
  isEvent,
  isSetUp,
  onSetEventEntityType,
}: SetUpNoticeProps) {
  if (!isEvent) {
    return (
      <NotEventTableNotice
        readOnly={readOnly}
        onSetEventEntityType={onSetEventEntityType}
      />
    );
  }
  if (isSetUp) {
    return <ReadyNotice table={table} />;
  }
  return (
    <Text c="text-secondary">
      {readOnly
        ? t`This table needs an event time and a person column before product analysis can use it.`
        : t`Pick the required columns to make this table available in product analysis.`}
    </Text>
  );
}

type ColumnRoleSectionProps = {
  title: string;
  table: Table;
  roleKeys: readonly EditableRoleKey[];
  isRequired: boolean;
  disabled: boolean;
  onChange: (roleKey: EventTableSettingKey, columnName: string | null) => void;
};

function ColumnRoleSection({
  title,
  table,
  roleKeys,
  isRequired,
  disabled,
  onChange,
}: ColumnRoleSectionProps) {
  return (
    <TableSectionGroup title={title}>
      <div className={S.container}>
        {roleKeys.map((roleKey) => (
          <Fragment key={roleKey}>
            <ColumnRoleInput
              table={table}
              roleKey={roleKey}
              label={getColumnRoleLabel(roleKey)}
              isRequired={isRequired}
              disabled={disabled}
              onChange={onChange}
            />
            {roleKey === "columns.person" && (
              <PeopleTablePrompt
                table={table}
                personColumnName={getColumnRoleValue(table, roleKey)}
                size="sm"
                className={S.underInput}
                setUpMessage={t`Link a people table to filter or break out by their properties.`}
                askAdminMessage={t`Ask an admin to link a people table to filter or break out by their properties.`}
              />
            )}
          </Fragment>
        ))}
      </div>
    </TableSectionGroup>
  );
}

type ReadyNoticeProps = {
  table: Table;
};

function ReadyNotice({ table }: ReadyNoticeProps) {
  const database = table.db;
  return (
    <Group justify="space-between" wrap="nowrap" gap="md">
      <Text c="text-secondary">
        {t`This table is ready for product analysis.`}
      </Text>
      <Menu position="bottom-end">
        <Menu.Target>
          <Button
            variant="filled"
            flex="0 0 auto"
            leftSection={<Icon name="add" />}
          >
            {t`New analysis`}
          </Button>
        </Menu.Target>
        <Menu.Dropdown>
          {getAnalysisKinds().map((kindInfo) => (
            <AnalysisKindMenuItem
              key={kindInfo.kind}
              kindInfo={kindInfo}
              to={Urls.newProductAnalysis(kindInfo.kind, table.id)}
              unavailableReason={
                database !== undefined &&
                !canDatabaseRunAnalysisKind(database, kindInfo.kind)
                  ? getUnsupportedDatabaseMessage()
                  : undefined
              }
            />
          ))}
        </Menu.Dropdown>
      </Menu>
    </Group>
  );
}

type NotEventTableNoticeProps = {
  readOnly: boolean;
  onSetEventEntityType: () => void;
};

function NotEventTableNotice({
  readOnly,
  onSetEventEntityType,
}: NotEventTableNoticeProps) {
  return (
    <TableSectionGroup>
      <Group justify="space-between" wrap="nowrap" gap="md">
        <Text c="text-secondary">
          {t`Only tables with an Event entity type can be used in product analysis.`}
        </Text>
        {!readOnly && (
          <Button
            variant="filled"
            flex="0 0 auto"
            onClick={onSetEventEntityType}
          >
            {t`Set entity type to Event`}
          </Button>
        )}
      </Group>
    </TableSectionGroup>
  );
}
