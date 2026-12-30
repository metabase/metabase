import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useLatest } from "react-use";
import { t } from "ttag";
import _ from "underscore";

import {
  useCopySandboxQuestionsMutation,
  useLazyTranslateSandboxQueryQuery,
} from "metabase/api";
import { getErrorMessage } from "metabase/api/utils/errors";
import {
  CardMetadataOverridesContext,
  type MetadataSelectorOpts,
  useMetadataProvider,
  useQuestionFromCard,
} from "metabase/metadata-store";
import { ADMIN_NAVBAR_HEIGHT } from "metabase/nav/components/AdminNavbar/constants";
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
  Loader,
  Modal,
  Stack,
  Text,
  Title,
} from "metabase/ui";
import type {
  AttributeRemappingsDraft,
  SandboxQueryDraft,
} from "metabase-enterprise/sandboxes/types";
import * as Lib from "metabase-lib";
import type {
  CardId,
  DatabaseId,
  DatasetQuery,
  SandboxQuestion,
  Table,
  UserAttributeKey,
} from "metabase-types/api";

import { useShownSandboxQuery } from "../../hooks/use-shown-sandbox-query";
import {
  getReachedQuestions,
  getSandboxQueryCard,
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

export type SandboxQueryEditorResult = SandboxQueryDraft & {
  remappings: AttributeRemappingsDraft;
};

export type SandboxQueryEditorProps = SandboxQueryDraft & {
  remappings: AttributeRemappingsDraft;
  attributes: UserAttributeKey[];
  policyTable: Table;
  onCancel: () => void;
  onDone: (result: SandboxQueryEditorResult) => void;
};

/**
 * Edits the query of a top sandbox question. The editor shows each snapshot of the draft under its original's id and
 * with its frozen columns, and the query reads the snapshots when it runs and on "Done". A saved question the query
 * comes to read is copied first; the copy reuses the draft's snapshots for what it reads.
 */
export function SandboxQueryEditor({
  query: initialQuery,
  questions: initialQuestions,
  remappings,
  attributes,
  policyTable,
  onCancel,
  onDone,
}: SandboxQueryEditorProps) {
  const [snapshotIds, setSnapshotIds] = useState(() =>
    initialQuestions.map(({ id }) => id),
  );
  const shown = useShownSandboxQuery(initialQuery, snapshotIds);
  const [initialShownQuery, setInitialShownQuery] = useState(shown.query);
  if (initialShownQuery == null && shown.query != null) {
    setInitialShownQuery(shown.query);
  }

  const handleChangeQuestions = useCallback(
    (questions: SandboxQuestion[]) =>
      setSnapshotIds(questions.map(({ id }) => id)),
    [],
  );

  if (initialShownQuery == null) {
    return (
      <Modal opened onClose={onCancel} title={t`Sandbox query`}>
        {shown.error != null ? (
          <Alert color="error" icon={<Icon name="warning" />}>
            {getErrorMessage(shown.error, t`This query can’t be shown.`)}
          </Alert>
        ) : (
          <Loader data-testid="sandbox-query-loading" />
        )}
      </Modal>
    );
  }

  return (
    <CardMetadataOverridesContext.Provider value={shown.cards}>
      <SandboxQueryEditorBody
        initialStoredQuery={initialQuery}
        initialShownQuery={initialShownQuery}
        initialQuestions={initialQuestions}
        initialRemappings={remappings}
        attributes={attributes}
        policyTable={policyTable}
        onChangeQuestions={handleChangeQuestions}
        onCancel={onCancel}
        onDone={onDone}
      />
    </CardMetadataOverridesContext.Provider>
  );
}

type SandboxQueryEditorBodyProps = {
  initialStoredQuery: DatasetQuery;
  initialShownQuery: DatasetQuery;
  initialQuestions: SandboxQuestion[];
  initialRemappings: AttributeRemappingsDraft;
  attributes: UserAttributeKey[];
  policyTable: Table;
  onChangeQuestions: (questions: SandboxQuestion[]) => void;
  onCancel: () => void;
  onDone: (result: SandboxQueryEditorResult) => void;
};

function SandboxQueryEditorBody({
  initialStoredQuery,
  initialShownQuery,
  initialQuestions,
  initialRemappings,
  attributes,
  policyTable,
  onChangeQuestions,
  onCancel,
  onDone,
}: SandboxQueryEditorBodyProps) {
  const metadataProvider = useMetadataProvider(policyTable.db_id);
  // `query` shows original ids; `questions` are the draft's snapshots.
  const [edited, setEdited] = useState<SandboxQueryDraft>({
    query: initialShownQuery,
    questions: initialQuestions,
  });
  const { query, questions } = edited;
  const questionsRef = useLatest(questions);
  const [remappings, setRemappings] = useState(initialRemappings);
  const [uiState, setUiState] = useState(getInitialUiState);
  const [isFinishing, setIsFinishing] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const [copySandboxQuestions] = useCopySandboxQuestionsMutation();
  const [translate] = useLazyTranslateSandboxQueryQuery();

  useEffect(() => {
    onChangeQuestions(questions);
  }, [questions, onChangeQuestions]);

  const libQuery = useMemo(
    () => Lib.fromJsQuery(metadataProvider, query),
    [metadataProvider, query],
  );
  const queryCard = useMemo(() => getSandboxQueryCard(query), [query]);
  const question = useQuestionFromCard(queryCard, WITH_SENSITIVE_FIELDS);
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

  const [isCopying, setIsCopying] = useState(false);
  const copyRequestRef = useRef(0);

  /** `draftQuestions`, with a copy of each question `draftQuery` reads that they hold no snapshot of. */
  const withCopies = async (
    draftQuery: DatasetQuery,
    draftQuestions: SandboxQuestion[],
  ): Promise<SandboxQuestion[]> => {
    const cardIds = getUncopiedIds(
      Lib.fromJsQuery(metadataProvider, draftQuery),
      draftQuestions,
    );
    if (cardIds.length === 0) {
      return draftQuestions;
    }
    const copied = await copySandboxQuestions({
      card_ids: cardIds,
      snapshot_ids: draftQuestions.map(({ id }) => id),
    }).unwrap();
    return [...draftQuestions, ...copied.questions];
  };

  /** `draftQuery` reading the snapshots `draftQuestions` by their own ids. */
  const toSnapshotIds = async (
    draftQuery: DatasetQuery,
    draftQuestions: SandboxQuestion[],
  ): Promise<DatasetQuery> =>
    draftQuestions.length === 0
      ? draftQuery
      : (
          await translate({
            query: draftQuery,
            snapshot_ids: draftQuestions.map(({ id }) => id),
            to: "snapshots",
          }).unwrap()
        ).query;

  const keepCopies = (before: SandboxQuestion[], after: SandboxQuestion[]) => {
    if (after !== before) {
      setEdited((draft) => ({ ...draft, questions: after }));
    }
  };

  /** Copies while the admin goes on editing. An edit made meanwhile supersedes the copy. */
  const copyInBackground = async (draft: SandboxQueryDraft) => {
    copyRequestRef.current += 1;
    const request = copyRequestRef.current;
    setIsCopying(true);
    try {
      const copied = await withCopies(draft.query, draft.questions);
      if (copyRequestRef.current !== request) {
        return;
      }
      keepCopies(draft.questions, copied);
      setIsCopying(false);
    } catch (copyError) {
      if (copyRequestRef.current === request) {
        setError(copyError);
        setIsCopying(false);
      }
    }
  };

  const handleChangeQuery = (newQuery: Lib.Query) => {
    const draft = { query: Lib.toJsQuery(newQuery), questions };
    setError(null);
    setEdited(draft);
    if (
      !Lib.queryDisplayInfo(newQuery).isNative &&
      getUncopiedIds(newQuery, questions).length > 0
    ) {
      copyInBackground(draft);
    } else {
      copyRequestRef.current += 1;
      setIsCopying(false);
    }
  };

  /** A run, a preview and the conversion to SQL read the draft's snapshots, never the originals the editor shows. */
  const transformRunQuery = async (runQuery: DatasetQuery) => {
    setError(null);
    try {
      const current = questionsRef.current;
      const copied = await withCopies(runQuery, current);
      keepCopies(current, copied);
      return await toSnapshotIds(runQuery, copied);
    } catch (runError) {
      setError(runError);
      throw runError;
    }
  };

  const handleDone = async () => {
    if (hasRemappingWithoutTarget(effectiveRemappings)) {
      setError(
        t`Each attribute remapping needs a target. Pick one, or remove the remapping.`,
      );
      return;
    }
    setError(null);
    setIsFinishing(true);
    try {
      // Unchanged, the stored query is kept as it is.
      if (
        _.isEqual(query, initialShownQuery) &&
        questions === initialQuestions &&
        getUncopiedIds(libQuery, questions).length === 0
      ) {
        onDone({
          query: initialStoredQuery,
          questions: initialQuestions,
          remappings: effectiveRemappings,
        });
        return;
      }
      const doneQuestions = await withCopies(query, questions);
      const doneQuery = await toSnapshotIds(query, doneQuestions);
      const snapshotIds = new Set(doneQuestions.map(({ id }) => id));
      const readIds = Lib.allSourceCardIds(
        Lib.fromJsQuery(metadataProvider, doneQuery),
      );
      if (readIds.some((id) => !snapshotIds.has(id))) {
        throw new Error(
          t`A saved question this query uses could not be copied.`,
        );
      }
      onDone({
        query: doneQuery,
        questions: getReachedQuestions(readIds, doneQuestions),
        remappings: effectiveRemappings,
      });
    } catch (doneError) {
      setError(doneError);
      setIsFinishing(false);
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
          <Stack gap="xs">
            <Title order={3}>{t`Sandbox query`}</Title>
            <Text size="sm" c="text-secondary">
              {t`Saved questions keep their ids here, and the query reads this sandbox’s copies of them. Snippets, segments, and measures are copied in when you save.`}
            </Text>
          </Stack>
          <Group>
            {isCopying && (
              <Group gap="xs" data-testid="sandbox-query-copying">
                <Loader size="xs" />
                <Text size="sm" c="text-secondary">{t`Copying question…`}</Text>
              </Group>
            )}
            <Button onClick={onCancel}>{t`Cancel`}</Button>
            <Button
              variant="filled"
              loading={isFinishing}
              disabled={isCopying}
              onClick={handleDone}
            >
              {t`Done`}
            </Button>
          </Group>
        </Group>
        {error != null && (
          <Box px="lg" pt="md">
            <Alert color="error" icon={<Icon name="warning" />}>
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
                onChangeQuery={handleChangeQuery}
                transformRunQuery={transformRunQuery}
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
                      queryCard={queryCard}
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

/** The ids `query` reads that are neither a snapshot of the draft nor the original of one. */
const getUncopiedIds = (
  query: Lib.Query,
  questions: SandboxQuestion[],
): CardId[] => {
  const known = new Set<CardId>();
  questions.forEach(({ id, source_question_id }) => {
    known.add(id);
    if (source_question_id != null) {
      known.add(source_question_id);
    }
  });
  return Lib.allSourceCardIds(query)
    .filter((id) => !known.has(id))
    .sort((a, b) => a - b);
};
