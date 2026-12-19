import { useDisclosure } from "@mantine/hooks";
import { useState } from "react";
import { t } from "ttag";

import { ForwardRefLink } from "metabase/common/components/Link";
import {
  FieldEmptyState,
  FieldSection,
  FieldValuesModal,
  PreviewSection,
  type PreviewType,
  SyncOptionsModal,
  TableSection,
} from "metabase/metadata/components";
import { useParams } from "metabase/router";
import { ActionIcon, Box, Flex, Group, Icon, Stack, Text } from "metabase/ui";
import * as Urls from "metabase/urls";
import type { FieldId, Table } from "metabase-types/api";

import { usePublishedTableLocation } from "../../hooks/use-published-table-location";

import S from "./TableFieldsTab.module.css";

interface TableFieldsTabProps {
  table: Table;
}

/** The Fields tab of the table in Data Studio, on this page's URLs. */
export function TableFieldsTab({ table }: TableFieldsTabProps) {
  const params = useParams<{ fieldId?: string }>();
  const { basePath, search } = usePublishedTableLocation();
  const fieldId = Urls.extractEntityId(params.fieldId);
  const field = table.fields?.find((field) => field.id === fieldId);
  const [previewType, setPreviewType] = useState<PreviewType>("table");
  const [isPreviewOpen, { close: closePreview, toggle: togglePreview }] =
    useDisclosure();
  const [isSyncModalOpen, { close: closeSyncModal, open: openSyncModal }] =
    useDisclosure();
  const [
    isFieldValuesModalOpen,
    { close: closeFieldValuesModal, open: openFieldValuesModal },
  ] = useDisclosure();

  const fieldsPath = `${basePath}/fields`;
  const getFieldHref = (fieldId: FieldId) =>
    `${fieldsPath}/${fieldId}${search}`;

  return (
    <>
      <Flex className={S.body} flex={1} miw={0} mih={0}>
        <Stack className={S.column} flex="8 1 0" miw={320} maw={640} mih={0}>
          <TableSection
            // Reset the component's state when the table changes, so
            // optimistic updates of one table don't show on another.
            key={table.id}
            table={table}
            fieldId={fieldId}
            getFieldHref={getFieldHref}
            onSyncOptionsClick={openSyncModal}
            pr="xl"
          />
        </Stack>
        {field != null && (
          <Stack
            className={S.column}
            flex="9 1 0"
            miw={320}
            maw={680}
            mih={0}
            px="xl"
            gap="0"
            pos="relative"
          >
            <Group
              justify="space-between"
              pt="xl"
              pb="lg"
              data-testid="field-section-header"
              pos="sticky"
              top={0}
              className={S.header}
              bg="background_page-secondary"
            >
              <Text fw="bold">{t`Field Details`}</Text>
              <ActionIcon
                variant="subtle"
                size="sm"
                component={ForwardRefLink}
                to={`${fieldsPath}${search}`}
                onClick={closePreview}
                aria-label={t`Close`}
              >
                <Icon name="close" />
              </ActionIcon>
            </Group>
            <FieldSection
              key={field.id}
              field={field}
              table={table}
              getFieldHref={getFieldHref}
              onPreviewClick={togglePreview}
              onFieldValuesClick={openFieldValuesModal}
              // PROTOTYPE: no analytics for edits made from this page
              onTrackMetadataChange={() => {}}
            />
          </Stack>
        )}
        {isPreviewOpen && field != null && (
          <Box flex="10 1 0" miw={504} maw={734} p="xl">
            <PreviewSection
              className={S.preview}
              field={field}
              table={table}
              previewType={previewType}
              onPreviewTypeChange={setPreviewType}
              onClose={closePreview}
            />
          </Box>
        )}
        {field == null && (
          <Flex align="center" flex="1" justify="center" miw={240}>
            <FieldEmptyState hasTable />
          </Flex>
        )}
      </Flex>

      <SyncOptionsModal
        isOpen={isSyncModalOpen}
        tableId={table.id}
        onClose={closeSyncModal}
      />

      {fieldId != null && (
        <FieldValuesModal
          fieldId={fieldId}
          isOpen={isFieldValuesModalOpen}
          onClose={closeFieldValuesModal}
        />
      )}
    </>
  );
}
