import { useMemo, useState } from "react";
import { t } from "ttag";

import { getErrorMessage } from "metabase/api/utils/errors";
import {
  type MetadataSelectorOpts,
  useMetadataProvider,
  useQuestionFromCard,
} from "metabase/metadata-store";
import { ADMIN_NAVBAR_HEIGHT } from "metabase/nav/constants";
import { QueryEditorWithParameters } from "metabase/parameters/components/QueryEditorWithParameters";
import {
  type QueryEditorUiOptions,
  getInitialUiState,
} from "metabase/querying/editor/components/QueryEditor";
import {
  Alert,
  Box,
  Button,
  Flex,
  Group,
  Icon,
  Modal,
  Stack,
  Text,
  Title,
} from "metabase/ui";
import type { AttributeRemappingsDraft } from "metabase-enterprise/sandboxes/types";
import * as Lib from "metabase-lib";
import type {
  DatabaseId,
  DatasetQuery,
  Table,
  UserAttributeKey,
} from "metabase-types/api";

import {
  getSandboxQuerySource,
  hasAnyRemapping,
  hasRemappingWithoutTarget,
  isPickerItemOnOtherDatabase,
  unsetMissingRemappingTargets,
} from "../../utils";
import {
  AttributeOptionsEmptyState,
  DataAttributeMappingEditor,
} from "../AttributeMappingEditor";

import S from "./SandboxQueryEditor.module.css";

// Hoisted: the metadata selector memoises on the options object.
const WITH_SENSITIVE_FIELDS: MetadataSelectorOpts = {
  includeSensitiveFields: true,
};

const getUiOptions = (databaseId: DatabaseId): QueryEditorUiOptions => ({
  cardType: "question",
  cardDisplay: "table",
  canChangeDatabase: false,
  canConvertToNative: true,
  canRunViaHotkey: true,
  shouldShowLibrary: false,
  hideSnippets: true,
  shouldDisableDataPickerItem: isPickerItemOnOtherDatabase(databaseId),
  shouldDisableDatabasePickerItem: ({ id }) => id !== databaseId,
});

export type SandboxQueryEditorProps = {
  query: DatasetQuery;
  remappings: AttributeRemappingsDraft;
  attributes: UserAttributeKey[];
  policyTable: Table;
  onCancel: () => void;
  /** Reject with an error message to keep the editor open. */
  onDone: (
    query: DatasetQuery,
    remappings: AttributeRemappingsDraft,
  ) => Promise<void>;
  doneErrorTitle?: string;
};

export function SandboxQueryEditor({
  query: initialQuery,
  remappings: initialRemappings,
  attributes,
  policyTable,
  onCancel,
  onDone,
  doneErrorTitle,
}: SandboxQueryEditorProps) {
  const metadataProvider = useMetadataProvider(policyTable.db_id);
  const [query, setQuery] = useState(initialQuery);
  const [remappings, setRemappings] = useState(initialRemappings);
  const [uiState, setUiState] = useState(getInitialUiState);
  const [isDone, setIsDone] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const [errorTitle, setErrorTitle] = useState<string>();

  const libQuery = useMemo(
    () => Lib.fromJsQuery(metadataProvider, query),
    [metadataProvider, query],
  );
  const questionSource = useMemo(() => getSandboxQuerySource(query), [query]);
  const question = useQuestionFromCard(
    questionSource.questionObject,
    WITH_SENSITIVE_FIELDS,
  );
  const effectiveRemappings = useMemo(
    () => unsetMissingRemappingTargets(remappings, question),
    [remappings, question],
  );
  const uiOptions = useMemo(
    () => getUiOptions(policyTable.db_id),
    [policyTable.db_id],
  );
  const canEditRemappings =
    attributes.length > 0 || hasAnyRemapping(remappings);

  const handleDone = async () => {
    setErrorTitle(undefined);
    if (hasRemappingWithoutTarget(effectiveRemappings)) {
      setError(
        t`Each attribute remapping needs a target. Pick one, or remove the remapping.`,
      );
      return;
    }
    setError(null);
    setIsDone(true);
    try {
      await onDone(query, effectiveRemappings);
    } catch (doneError) {
      setError(doneError);
      setErrorTitle(doneErrorTitle);
      setIsDone(false);
    }
  };

  return (
    <Modal.Root
      opened
      size="auto"
      closeOnEscape={false}
      onClose={onCancel}
      classNames={{ inner: S.inner, content: S.content, body: S.body }}
      styles={{ inner: { top: ADMIN_NAVBAR_HEIGHT } }}
    >
      <Modal.Overlay top={ADMIN_NAVBAR_HEIGHT} />
      <Modal.Content aria-label={t`Sandbox query`}>
        <Group justify="space-between" px="lg" py="md" className={S.header}>
          <Title order={3}>{t`Sandbox query`}</Title>
          <Group>
            <Button onClick={onCancel}>{t`Cancel`}</Button>
            <Button variant="filled" loading={isDone} onClick={handleDone}>
              {t`Done`}
            </Button>
          </Group>
        </Group>
        {error != null && (
          <Box px="lg" pt="md">
            <Alert
              color="error"
              icon={<Icon name="warning" />}
              title={errorTitle}
            >
              {getErrorMessage(error, t`This query can’t be used.`)}
            </Alert>
          </Box>
        )}
        <Modal.Body>
          <Flex flex={1} mih={0}>
            <Flex flex={1} miw={0} direction="column">
              <QueryEditorWithParameters
                query={libQuery}
                uiState={uiState}
                uiOptions={uiOptions}
                parametersAreUserVisible={false}
                parametersCanBeRequired={false}
                onChangeQuery={(newQuery) => setQuery(Lib.toJsQuery(newQuery))}
                onChangeUiState={setUiState}
              />
            </Flex>
            <Box p="lg" className={S.remappings}>
              <Stack gap="sm">
                <Text fw="bold">{t`Attribute remappings`}</Text>
                {canEditRemappings ? (
                  <>
                    <Text size="sm" c="text-secondary">
                      {t`You can optionally add filters based on user attributes. They are applied on top of this query.`}
                    </Text>
                    <DataAttributeMappingEditor
                      value={remappings}
                      policyTable={policyTable}
                      onChange={setRemappings}
                      shouldUseSavedQuestion
                      questionSource={questionSource}
                      attributesOptions={attributes.filter(
                        (attribute) => !(attribute in remappings),
                      )}
                    />
                  </>
                ) : (
                  <AttributeOptionsEmptyState
                    title={t`To add additional filters, your users need to have some attributes`}
                  />
                )}
              </Stack>
            </Box>
          </Flex>
        </Modal.Body>
      </Modal.Content>
    </Modal.Root>
  );
}
