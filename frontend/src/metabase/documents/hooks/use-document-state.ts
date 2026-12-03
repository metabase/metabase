import type { JSONContent } from "@tiptap/react";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";

import { useDispatch } from "metabase/redux";
import type { CardEmbedRef } from "metabase/redux/store/documents";
import type { DocumentContent } from "metabase-types/api";

import { setCardEmbeds } from "../documents.slice";
import { doesDocumentNeedMigration } from "../utils/editorNodeUtils";

export function useDocumentState(documentData?: {
  name: string;
  document: DocumentContent;
}) {
  const dispatch = useDispatch();
  const serverTitle = documentData?.name;
  const [title, setTitle] = useState<{
    serverTitle: string | undefined;
    draft?: string;
    submitted?: { name: string; draft: string | undefined };
  }>(() => ({ serverTitle }));
  if (title.serverTitle !== serverTitle) {
    // A save response must not overwrite edits made after that save started.
    setTitle({
      serverTitle,
      draft:
        title.submitted &&
        serverTitle === title.submitted.name &&
        title.draft !== title.submitted.draft
          ? title.draft
          : undefined,
    });
  }
  const documentTitle = title.draft ?? serverTitle ?? "";
  const setDocumentTitle = useCallback((draft: string) => {
    setTitle((current) => ({ ...current, draft }));
  }, []);
  const setSubmittedTitle = useCallback((name: string | undefined) => {
    setTitle((current) => ({
      ...current,
      submitted:
        name === undefined ? undefined : { name, draft: current.draft },
    }));
  }, []);
  const [documentContent, setDocumentContent] = useState<JSONContent | null>(
    null,
  );
  const serverContent = documentData?.document;
  const documentNeedsMigration = useMemo(
    () => serverContent != null && doesDocumentNeedMigration(serverContent),
    [serverContent],
  );
  const previousEmbedsRef = useRef<CardEmbedRef[]>([]);

  useEffect(() => {
    setDocumentContent(serverContent ?? null);
  }, [serverContent]);

  const updateCardEmbeds = useCallback(
    (newEmbeds: CardEmbedRef[]) => {
      const prevEmbeds = previousEmbedsRef.current;
      const hasChanged =
        newEmbeds.length !== prevEmbeds.length ||
        newEmbeds.some(
          (embed, index) =>
            !prevEmbeds[index] ||
            embed.id !== prevEmbeds[index].id ||
            embed.name !== prevEmbeds[index].name ||
            embed.stored_result_id !== prevEmbeds[index].stored_result_id ||
            embed.sort !== prevEmbeds[index].sort,
        );

      if (hasChanged) {
        previousEmbedsRef.current = newEmbeds;
        dispatch(setCardEmbeds(newEmbeds));
      }
    },
    [dispatch],
  );

  return {
    documentTitle,
    setDocumentTitle,
    setSubmittedTitle,
    documentContent,
    setDocumentContent,
    documentNeedsMigration,
    updateCardEmbeds,
  };
}
