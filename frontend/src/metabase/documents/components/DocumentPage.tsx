/* eslint-disable @typescript-eslint/no-unsafe-argument -- FIXME: any-typed values */
import { useForceUpdate } from "@mantine/hooks";
import {
  type ReactNode,
  useCallback,
  useEffect,
  useMemo,
  useState,
} from "react";
import { usePrevious } from "react-use";
import { t } from "ttag";

import {
  useCopyDocumentMutation,
  useCreateBookmarkMutation,
  useDeleteBookmarkMutation,
  useListBookmarksQuery,
} from "metabase/api";
import { canonicalCollectionId } from "metabase/common/collections/utils";
import { ConfirmModal } from "metabase/common/components/ConfirmModal";
import { CopyModal } from "metabase/common/components/CopyModal";
import {
  LeaveConfirmModal,
  LeaveRouteConfirmModal,
} from "metabase/common/components/LeaveConfirmModal";
import { CollectionPickerModal } from "metabase/common/components/Pickers/CollectionPicker";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { useDispatch, useSelector } from "metabase/redux";
import { setErrorPage } from "metabase/redux/app";
import { Outlet, useLocation, useNavigate, useParams } from "metabase/router";
import { Box } from "metabase/ui";
import { extractEntityId } from "metabase/urls";
import * as Urls from "metabase/urls";

import {
  trackDocumentBookmark,
  trackDocumentCreated,
  trackDocumentDuplicated,
  trackDocumentUnsavedChangesWarningDisplayed,
  trackDocumentUpdated,
} from "../analytics";
import type { DocumentDraftState } from "../autosave/autosave-session";
import { getBackupBody, withNewDraftCardIds } from "../autosave/backup-content";
import {
  PrefetchQueueProvider,
  usePrefetchQueue,
} from "../contexts/PrefetchQueueContext";
import { PrintContext } from "../contexts/PrintContext";
import { ScrollContainerProvider } from "../contexts/ScrollContainerContext";
import {
  addDraftCards,
  closeSidebar,
  generateDraftCardId,
  openHistorySidebar,
  resetDocuments,
  setChildTargetId,
  setHasUnsavedChanges,
} from "../documents.slice";
import {
  useDocumentAutosave,
  useDocumentAutosaveTracking,
  useRestorableDocumentBackup,
} from "../hooks/use-document-autosave";
import { useDocumentEditor } from "../hooks/use-document-editor";
import { usePrintContextValue } from "../hooks/use-print-context-value";
import { useSyncCommentsSidebar } from "../hooks/use-sync-comments-sidebar";
import {
  getDraftCardOriginalIds,
  getDraftCards,
  getSelectedEmbedIndex,
  getSelectedQuestionId,
  getSidebarMode,
} from "../selectors";

import { DocumentArchivedEntityBanner } from "./DocumentArchivedEntityBanner";
import { DocumentHeader } from "./DocumentHeader";
import styles from "./DocumentPage.module.css";
import { DocumentRevisionHistorySidebar } from "./DocumentRevisionHistorySidebar";
import { Editor } from "./Editor";
import { EmbedQuestionSettingsSidebar } from "./EmbedQuestionSettingsSidebar";
import { EmbedTimelineSidebar } from "./EmbedTimelineSidebar";

// The prefetch queue tracks every card embed's in-flight load, so it doubles
// as the print-readiness signal: printing waits until nothing is loading.
const DocumentPrintContextProvider = ({
  children,
}: {
  children: ReactNode;
}) => {
  const prefetchQueue = usePrefetchQueue();
  const areDocumentCardsReadyForPrint = useCallback(
    () => !prefetchQueue?.hasInflightLoads(),
    [prefetchQueue],
  );
  const printContextValue = usePrintContextValue({
    isReady: areDocumentCardsReadyForPrint,
  });

  return (
    <PrintContext.Provider value={printContextValue}>
      {children}
    </PrintContext.Provider>
  );
};

export const DocumentPage = () => {
  const location = useLocation();
  const { documentId: paramsDocumentId, childTargetId: paramsChildTargetId } =
    useParams<{
      documentId: string;
      childTargetId: string;
    }>();
  const previousLocationKey = usePrevious(location.key);
  const forceUpdate = useForceUpdate();
  const dispatch = useDispatch();
  const navigate = useNavigate();

  const selectedQuestionId = useSelector(getSelectedQuestionId);
  const selectedEmbedIndex = useSelector(getSelectedEmbedIndex);
  const sidebarMode = useSelector(getSidebarMode);
  const [mainContentEl, setMainContentEl] = useState<HTMLDivElement | null>(
    null,
  );
  const [copyDocument] = useCopyDocumentMutation();
  const [duplicateModalMode, setDuplicateModalMode] = useState<
    "duplicate" | "leave" | null
  >(null);

  const documentId =
    paramsDocumentId === "new" ? "new" : extractEntityId(paramsDocumentId);

  const autosave = useDocumentAutosave(documentId);
  const autosaveSession = autosave?.session;
  const [isRestoreBackupModalOpen, setIsRestoreBackupModalOpen] =
    useState(false);
  const draftCards = useSelector(getDraftCards);
  const draftCardOriginalIds = useSelector(getDraftCardOriginalIds);

  const {
    editorInstance,
    setEditorInstance,
    collectionPickerMode,
    setCollectionPickerMode,
    editorContainerRef,
    isNavigationScheduled,
    scheduleNavigation,
    isNewDocument,
    isSaving,
    documentData,
    isDocumentLoading,
    error,
    canWrite,
    documentTitle,
    setDocumentTitle,
    documentContent,
    setDocumentContent,
    updateCardEmbeds,
    hasUnsavedChanges,
    showSaveButton,
    handleChange,
    handleSave,
    handleUpdate,
    handleQuestionSelect,
  } = useDocumentEditor({
    documentId,
    onDocumentCreated: (document) => {
      trackDocumentCreated(document);
      autosaveSession?.discard();
    },
    onDocumentUpdated: (document) => {
      trackDocumentUpdated(document, "standalone");
      autosaveSession?.discard();
    },
  });

  const getDraftState = (): DocumentDraftState => {
    if (!editorInstance || editorInstance.isDestroyed) {
      return { status: "unavailable" };
    }
    if (!canWrite || !hasUnsavedChanges()) {
      return { status: "clean" };
    }
    return {
      status: "dirty",
      draft: {
        title: documentTitle,
        baseUpdatedAt: documentData?.updated_at ?? null,
        body: getBackupBody({
          document: editorInstance.getJSON(),
          draftCards,
          draftCardOriginalIds,
        }),
      },
    };
  };

  const restorableBackup = useRestorableDocumentBackup(
    autosave,
    documentId,
    isNewDocument ? null : documentData?.updated_at,
  );

  useDocumentAutosaveTracking({
    session: autosaveSession,
    editor: editorInstance,
    getDraftState,
  });

  const handleTitleChange = useCallback(
    (title: string) => {
      setDocumentTitle(title);
      autosaveSession?.notifyChange();
    },
    [autosaveSession, setDocumentTitle],
  );

  const handleRestoreBackup = () => {
    setIsRestoreBackupModalOpen(false);
    if (!autosaveSession || !editorInstance || !restorableBackup) {
      return;
    }

    // The backup stays in the store, so that the restored changes are not lost before the user saves them.
    autosaveSession.adopt(restorableBackup);

    const restored = withNewDraftCardIds(
      restorableBackup.body,
      generateDraftCardId,
    );
    dispatch(
      addDraftCards({
        draftCards: restored.draftCards,
        draftCardOriginalIds: restored.draftCardOriginalIds,
      }),
    );
    setDocumentTitle(restorableBackup.title);
    editorInstance.commands.setContent(restored.document);
    autosaveSession.notifyChange();
  };

  const { data: bookmarks = [] } = useListBookmarksQuery(undefined, {
    skip: isNewDocument,
  });
  const [createBookmark] = useCreateBookmarkMutation();
  const [deleteBookmark] = useDeleteBookmarkMutation();

  const isBookmarked = Boolean(
    bookmarks.find(
      ({ type, item_id }) => type === "document" && item_id === documentId,
    ),
  );

  useEffect(() => {
    if (error) {
      dispatch(setErrorPage(error));
    }
  }, [dispatch, error]);

  // Reset state when we navigate back to /new
  const resetDocument = useCallback(() => {
    autosaveSession?.seal();
    setDocumentTitle("");
    setDocumentContent(null);
    dispatch(setHasUnsavedChanges(false));
    editorInstance?.commands.clearContent();
    editorInstance?.commands.focus();
    dispatch(resetDocuments());
  }, [
    autosaveSession,
    dispatch,
    editorInstance,
    setDocumentContent,
    setDocumentTitle,
  ]);

  useEffect(() => {
    dispatch(setChildTargetId(paramsChildTargetId));
  }, [dispatch, paramsChildTargetId]);

  const handleCloseComments = useCallback(() => {
    navigate(".", { relative: "route" }); // remove the "/comments" path
  }, [navigate]);

  useSyncCommentsSidebar({
    areCommentsOpen: paramsChildTargetId != null,
    onCloseComments: handleCloseComments,
  });

  const handleDuplicate = useCallback(() => {
    if (hasUnsavedChanges()) {
      setDuplicateModalMode("leave");
      return;
    }
    setDuplicateModalMode("duplicate");
  }, [hasUnsavedChanges]);

  const handleToggleBookmark = useCallback(() => {
    if (!documentId) {
      return;
    }

    if (!isBookmarked) {
      trackDocumentBookmark();
    }

    if (isBookmarked) {
      deleteBookmark({ type: "document", id: documentId });
    } else {
      createBookmark({ type: "document", id: documentId });
    }
  }, [isBookmarked, deleteBookmark, createBookmark, documentId]);

  const handleShowHistory = useCallback(() => {
    dispatch(openHistorySidebar());
  }, [dispatch]);

  const focusEditorBody = useCallback(() => {
    editorInstance?.commands.focus("start");
  }, [editorInstance]);

  usePageTitle(documentData?.name || t`New document`, { titleIndex: 1 });

  // A "New document" click from `/document/new` targets the URL we are already
  // on, so nothing unmounts. v7 mints a fresh `location.key` for it (the click
  // resolves as a replace), and that key is what marks the re-entry.
  const isLeaveConfirmModalOpen = useMemo(
    () =>
      hasUnsavedChanges() &&
      isNewDocument &&
      location.key !== previousLocationKey,
    [hasUnsavedChanges, isNewDocument, location.key, previousLocationKey],
  );

  useEffect(() => {
    if (isLeaveConfirmModalOpen) {
      trackDocumentUnsavedChangesWarningDisplayed(documentData);
    }
  }, [isLeaveConfirmModalOpen, documentData]);

  return (
    <PrefetchQueueProvider>
      <DocumentPrintContextProvider>
        <Box className={styles.documentPage}>
          {documentData?.archived && <DocumentArchivedEntityBanner />}
          <Box className={styles.contentArea}>
            <Box className={styles.mainContent} ref={setMainContentEl}>
              <ScrollContainerProvider value={mainContentEl}>
                <Box className={styles.documentContainer}>
                  <DocumentHeader
                    document={documentData}
                    documentTitle={documentTitle}
                    isNewDocument={isNewDocument}
                    canWrite={canWrite ?? false}
                    showSaveButton={showSaveButton ?? false}
                    isBookmarked={isBookmarked}
                    onTitleChange={handleTitleChange}
                    onTitleSubmit={focusEditorBody}
                    onSave={() => {
                      if (isNewDocument) {
                        setCollectionPickerMode("save");
                      } else {
                        handleSave();
                      }
                    }}
                    onMove={() => setCollectionPickerMode("move")}
                    onDuplicate={handleDuplicate}
                    onToggleBookmark={handleToggleBookmark}
                    onArchive={() => handleUpdate({ archived: true })}
                    onShowHistory={handleShowHistory}
                    canRestoreBackup={restorableBackup !== null}
                    onRestoreBackup={() => setIsRestoreBackupModalOpen(true)}
                  />
                  <Editor
                    onEditorReady={setEditorInstance}
                    onCardEmbedsChange={updateCardEmbeds}
                    onQuestionSelect={handleQuestionSelect}
                    initialContent={documentContent}
                    onChange={handleChange}
                    editable={canWrite && !isSaving}
                    isLoading={isDocumentLoading}
                    editorContainerRef={editorContainerRef}
                  />
                </Box>
              </ScrollContainerProvider>
            </Box>

            {sidebarMode === "viz-settings" &&
              selectedQuestionId &&
              selectedEmbedIndex !== null &&
              editorInstance && (
                <Box
                  className={styles.sidebar}
                  data-testid="document-card-sidebar"
                >
                  <EmbedQuestionSettingsSidebar
                    cardId={selectedQuestionId}
                    editorInstance={editorInstance}
                  />
                </Box>
              )}

            {sidebarMode === "timeline-events" &&
              selectedQuestionId &&
              selectedEmbedIndex !== null &&
              editorInstance && (
                <Box
                  className={styles.sidebar}
                  data-testid="document-timeline-sidebar"
                >
                  <EmbedTimelineSidebar
                    cardId={selectedQuestionId}
                    selectedEmbedIndex={selectedEmbedIndex}
                    editorInstance={editorInstance}
                    collectionId={documentData?.collection_id ?? null}
                  />
                </Box>
              )}

            {collectionPickerMode && (
              <CollectionPickerModal
                title={t`Where should we save this document?`}
                onClose={() => setCollectionPickerMode(null)}
                entityType="document"
                value={{
                  id: documentData?.collection_id ?? "root",
                  model: "collection",
                }}
                onChange={(collection) => {
                  if (collectionPickerMode === "save") {
                    handleSave(canonicalCollectionId(collection.id));
                    setCollectionPickerMode(null);
                  } else if (collectionPickerMode === "move") {
                    handleUpdate({
                      collection_id: canonicalCollectionId(collection.id),
                    });
                  }
                }}
              />
            )}

            {duplicateModalMode === "duplicate" && documentData && (
              <CopyModal
                entityType="documents"
                onClose={() => setDuplicateModalMode(null)}
                onSaved={(document) => {
                  setDuplicateModalMode(null);
                  scheduleNavigation(() => {
                    navigate(Urls.document(document));
                  });
                }}
                entityObject={documentData}
                title={t`Duplicate "${documentData?.name}"`}
                overwriteOnInitialValuesChange
                copy={async (object) => {
                  if (!documentData?.id) {
                    throw new Error(
                      "Cannot duplicate document that has not been saved",
                    );
                  }

                  const response = await copyDocument({
                    ...object,
                    id: documentData.id,
                  });

                  if (!response.data) {
                    throw (
                      response.error ??
                      new Error("Failed to duplicate document")
                    );
                  }

                  const _document = response.data;
                  trackDocumentDuplicated(_document);
                  return _document;
                }}
              />
            )}

            {sidebarMode === "comments" && <Outlet />}

            <ConfirmModal
              opened={isRestoreBackupModalOpen && restorableBackup !== null}
              title={t`Restore edits?`}
              message={t`This browser has edits to this document that weren't saved. Would you like to restore them? You can continue editing before you save a new version of the document.`}
              confirmButtonText={t`Restore`}
              onConfirm={handleRestoreBackup}
              onClose={() => setIsRestoreBackupModalOpen(false)}
            />

            <LeaveRouteConfirmModal
              // `key` remounts this modal when navigating between different documents or to a new document.
              // The `route` doesn't change in that scenario which prevents the modal from closing when you confirm you want to discard your changes.
              key={location.key}
              isEnabled={hasUnsavedChanges() && !isNavigationScheduled}
              onOpenChange={(open) => {
                if (open) {
                  trackDocumentUnsavedChangesWarningDisplayed(documentData);
                }
              }}
            />

            <LeaveConfirmModal
              // only applies when going from /new -> /new
              opened={isLeaveConfirmModalOpen}
              onConfirm={resetDocument}
              onClose={() => forceUpdate()}
            />

            <ConfirmModal
              // only applies when trying to duplicate a document that has unsaved changes
              opened={duplicateModalMode === "leave"}
              confirmButtonText={t`Save changes`}
              confirmButtonProps={{ color: "brand" }}
              data-testid="save-confirmation"
              message={t`You need to save before you can duplicate this document.`}
              title={t`Save your changes first`}
              onConfirm={async () => {
                if ((await handleSave())?.error) {
                  throw new Error("Failed to save document");
                }
                setDuplicateModalMode("duplicate");
              }}
              onClose={() => setDuplicateModalMode(null)}
            />
          </Box>
          {sidebarMode === "history" && documentData && (
            <Box
              className={styles.sidebar}
              data-testid="document-history-sidebar"
            >
              <DocumentRevisionHistorySidebar
                document={documentData}
                onClose={() => dispatch(closeSidebar())}
              />
            </Box>
          )}
        </Box>
      </DocumentPrintContextProvider>
    </PrefetchQueueProvider>
  );
};
