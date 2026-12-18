import { useDisclosure } from "@mantine/hooks";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { t } from "ttag";

import { skipToken, useGetCardQuery } from "metabase/api";
import { NotFound } from "metabase/common/components/ErrorPages";
import { LeaveRouteConfirmModal } from "metabase/common/components/LeaveConfirmModal";
import { Link } from "metabase/common/components/Link";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import {
  PaneHeader,
  PaneHeaderActions,
  PaneHeaderInput,
} from "metabase/common/data-studio/components/PaneHeader";
import { useMetadataProvider } from "metabase/metadata-store";
import { loadQueryEditorWithParameters } from "metabase/parameters/components/QueryEditorWithParameters";
import { PLUGIN_TRANSFORMS_PYTHON } from "metabase/plugins";
import { getInitialUiState } from "metabase/querying/editor/components/QueryEditor";
import { useSelector } from "metabase/redux";
import { type Location, useNavigate, useParams } from "metabase/router";
import { useTransformSourceDatabases } from "metabase/transforms/hooks/use-transform-source-databases";
import { canCreateTransforms } from "metabase/transforms/selectors";
import { Box, Center } from "metabase/ui";
import * as Urls from "metabase/urls";
import * as Lib from "metabase-lib";
import type {
  Database,
  DraftTransformSource,
  Transform,
} from "metabase-types/api";

import { TransformEditor } from "../../components/TransformEditor";
import {
  TransformEditorSkeleton,
  TransformPageSkeleton,
} from "../../components/TransformSkeletons";
import { NAME_MAX_LENGTH } from "../../constants";
import { useSourceState } from "../../hooks/use-source-state";
import { getValidationResult, isCompleteSource } from "../../utils";

import { CreateTransformModal } from "./CreateTransformModal";
import {
  getInitialCardSource,
  getInitialNativeSource,
  getInitialPythonSource,
  getInitialQuerySource,
} from "./utils";

type NewTransformPageProps = {
  initialSource: DraftTransformSource;
};

function NewTransformPage({ initialSource }: NewTransformPageProps) {
  const canCreate = useSelector(canCreateTransforms);

  if (!canCreate) {
    return (
      <PageContainer pos="relative" data-testid="transform-query-editor">
        <PaneHeader
          breadcrumbs={
            <DataStudioBreadcrumbs>
              <Link key="transform-list" to={Urls.transformList()}>
                {t`Data transformation`}
              </Link>
            </DataStudioBreadcrumbs>
          }
        />
        <NotFound />
      </PageContainer>
    );
  }

  return <NewTransformPageLoader initialSource={initialSource} />;
}

function NewTransformPageLoader({ initialSource }: NewTransformPageProps) {
  const {
    databases,
    isLoading: isLoadingDatabases,
    error,
  } = useTransformSourceDatabases();

  const isEditorLoaded = useQueryEditorChunk();
  const isLoading = isLoadingDatabases || !isEditorLoaded;

  if (isLoading) {
    return <NewTransformPageSkeleton />;
  }

  if (error != null || databases == null) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper error={error} />
      </Center>
    );
  }

  return (
    <NewTransformPageBody initialSource={initialSource} databases={databases} />
  );
}

type NewTransformPageBodyProps = {
  initialSource: DraftTransformSource;
  databases: Database[];
};

function NewTransformPageBody({
  initialSource,
  databases,
}: NewTransformPageBodyProps) {
  const { source, isDirty, setSource } = useSourceState({ initialSource });
  const [name, setName] = useState("");
  const [uiState, setUiState] = useState(getInitialUiState);
  const metadataProvider = useMetadataProvider(
    source.type === "query" ? source.query.database : null,
  );
  const [isModalOpened, { open: openModal, close: closeModal }] =
    useDisclosure();
  const [isLeaveWarningOpen, setIsLeaveWarningOpen] = useState(false);
  const navigate = useNavigate();

  const validationResult = useMemo(() => {
    return source.type === "query"
      ? getValidationResult(Lib.fromJsQuery(metadataProvider, source.query))
      : PLUGIN_TRANSFORMS_PYTHON.getPythonSourceValidationResult(source);
  }, [source, metadataProvider]);

  const isSavedRef = useRef(false);

  const handleCreate = (transform: Transform) => {
    isSavedRef.current = true;
    navigate(Urls.transform(transform.id));
  };

  const handleCancel = () => {
    navigate(Urls.transformList());
  };

  const isLocationAllowed = useCallback(
    (location?: Location) => !location || isSavedRef.current,
    [],
  );

  return (
    <>
      <PageContainer pos="relative" data-testid="transform-query-editor">
        <PaneHeader
          title={
            <PaneHeaderInput
              initialValue={name}
              placeholder={t`New transform`}
              maxLength={NAME_MAX_LENGTH}
              isOptional
              onChange={setName}
            />
          }
          actions={
            <PaneHeaderActions
              errorMessage={validationResult.errorMessage}
              isValid={validationResult.isValid}
              isDirty
              onSave={openModal}
              onCancel={handleCancel}
            />
          }
          breadcrumbs={
            <DataStudioBreadcrumbs>
              <Link key="transform-list" to={Urls.transformList()}>
                {t`Data transformation`}
              </Link>
              {t`New transform`}
            </DataStudioBreadcrumbs>
          }
        />
        <Box
          w="100%"
          bg="background_page-primary"
          bdrs="sm"
          bd="1px solid var(--mb-color-border-neutral)"
          flex={1}
          style={{
            overflow: "hidden",
          }}
        >
          {source.type === "python" ? (
            <PLUGIN_TRANSFORMS_PYTHON.TransformEditor
              source={source}
              isEditMode
              onChangeSource={setSource}
            />
          ) : (
            <TransformEditor
              isEditMode
              source={source}
              uiState={uiState}
              databases={databases}
              onChangeSource={setSource}
              onChangeUiState={setUiState}
            />
          )}
        </Box>
      </PageContainer>
      {isModalOpened && isCompleteSource(source) && (
        <CreateTransformModal
          source={source}
          defaultValues={{ name }}
          closeOnEscape={!isLeaveWarningOpen}
          onCreate={handleCreate}
          onClose={closeModal}
        />
      )}
      <LeaveRouteConfirmModal
        isEnabled={isDirty}
        isLocationAllowed={isLocationAllowed}
        onOpenChange={setIsLeaveWarningOpen}
      />
    </>
  );
}

export function NewQueryTransformPage() {
  const initialSource = useMemo(() => getInitialQuerySource(), []);
  return <NewTransformPage initialSource={initialSource} />;
}

export function NewNativeTransformPage() {
  const initialSource = useMemo(() => getInitialNativeSource(), []);
  return <NewTransformPage initialSource={initialSource} />;
}

export function NewPythonTransformPage() {
  const initialSource = useMemo(() => getInitialPythonSource(), []);
  return <NewTransformPage initialSource={initialSource} />;
}

type NewCardTransformPageParams = {
  cardId: string;
};

export function NewCardTransformPage() {
  const params = useParams<NewCardTransformPageParams>();
  const cardId = Urls.extractEntityId(params.cardId);
  const {
    data: card,
    isLoading,
    error,
  } = useGetCardQuery(cardId != null ? { id: cardId } : skipToken);

  const initialSource = useMemo(
    () => (card != null ? getInitialCardSource(card) : undefined),
    [card],
  );

  if (isLoading) {
    return <NewTransformPageSkeleton />;
  }

  if (error || initialSource == null) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper error={error} />
      </Center>
    );
  }

  return <NewTransformPage initialSource={initialSource} />;
}

function NewTransformPageSkeleton() {
  return (
    <TransformPageSkeleton withIcon={false} withTabs={false}>
      <TransformEditorSkeleton />
    </TransformPageSkeleton>
  );
}

// The editor is a separate chunk. Folding it into the wait this page already
// does for its own data means one wait rather than two in a row.
const useQueryEditorChunk = () => {
  const [isLoaded, setIsLoaded] = useState(false);
  useEffect(() => {
    let cancelled = false;
    loadQueryEditorWithParameters().then(() => {
      if (!cancelled) {
        setIsLoaded(true);
      }
    });
    return () => {
      cancelled = true;
    };
  }, []);
  return isLoaded;
};
